"""Where each scouter stands (Rscribe plan T7.11; migration 0040): `PUT /devices/{id}/state` and the server's own moves.

States: `off_shift`, `available`, `reporting` (a Session is open: the plan's "recording", a word the contract
keeps out, 12 R10), `verifying` (a transcript waits for their check), `en_route`, `on_job`, `unavailable`.
`stale` is derived, never stored: on shift and no word from the phone for `STALE_AFTER_S` (`STALE_SQL`).

Who moves a scouter:

* **The phone**, on every change and every minute during a shift (T7.12). Idempotent by `at`: the same `at`
  again answers as before, an older one changes nothing. A phone's `available` is refined by what the server
  knows: a transcript still waiting for the scouter's check keeps them `verifying`, and an `on_job` or
  `en_route` the server set keeps until the server clears it (the work order is done). Any other state the
  phone sends wins: it knows best that a report is being given or that the shift is over.
* **The server**: a transcript that starts waiting makes an `available` scouter `verifying`, and its check or
  its timeout settles them (`verifying` the next waiting one, else `available`); moving their crew's work
  order to `in_progress` makes the caller `on_job`, and `complete`/`cancelled` settles everyone on it (the
  caller at once; crew mates, whose rows a field worker can't see, in a `scouter_settle` job). There
  is no separate "accept" step for a work order in the api; `en_route` comes from the phone.

Positions (D1): with the org's `live_positions` on, the phone's fix is stored (`live`); off, it is dropped
unread and the scouter is placed at their latest report (`last_report`). History (`scouter_state_event`) is
one row per change, not per heartbeat, and is deleted with the trail (retention.py).

The dashboard hears `scouter_state` at most once per scouter per `EVENT_EVERY_S`: a change inside the window
queues one trailing event for its end, so the last change is never left unannounced.
"""

from __future__ import annotations

import math
from datetime import datetime, timedelta
from typing import Annotated, Any, Literal
from uuid import UUID

from fastapi import APIRouter, Depends, Path, Request
from fastapi.responses import JSONResponse
from pydantic import AwareDatetime, BaseModel, ConfigDict, Field

from . import config, feed, jobqueue
from .auth import READ
from .db import Database, Principal
from .deps import db, require
from .events import emit
from .problems import ApiError

router = APIRouter(tags=["devices"])

State = Literal["off_shift", "available", "reporting", "verifying", "en_route", "on_job", "unavailable"]
STATES: tuple[str, ...] = State.__args__  # type: ignore[attr-defined]
STALE_AFTER_S = 300
EVENT_EVERY_S = 10
RATE_PER_MIN = 30
FUTURE_SLACK = timedelta(minutes=5)
#: Kept by the server against a phone's `available` until the server itself clears them.
SERVER_HELD = frozenset({"on_job", "en_route"})
#: SQL over `app.scouter_state s`: on shift and no heartbeat for STALE_AFTER_S (the roster's flag, T7.13).
STALE_SQL = (f"(s.state <> 'off_shift' AND (s.heartbeat_at IS NULL "
             f"OR s.heartbeat_at < now() - make_interval(secs => {STALE_AFTER_S})))")

ULID = r"^[0-9A-HJKMNP-TV-Z]{26}$"
WO = r"^wo_[0-9a-f]{32}$"


class Position(BaseModel):
    model_config = ConfigDict(extra="forbid")
    lat: Annotated[float, Field(ge=-90, le=90)]
    lon: Annotated[float, Field(ge=-180, le=180)]
    acc_m: Annotated[float, Field(ge=0)] | None = None
    fix_at: AwareDatetime | None = None


class StateReport(BaseModel):
    model_config = ConfigDict(extra="forbid")
    state: State
    at: AwareDatetime
    reason: Annotated[str, Field(max_length=200)] | None = None
    position: Position | None = None
    battery: Annotated[int, Field(ge=0, le=100)] | None = None
    shift_id: Annotated[str, Field(min_length=1, max_length=64)] | None = None
    session_id: Annotated[str, Field(pattern=ULID)] | None = None
    work_order_id: Annotated[str, Field(pattern=WO)] | None = None


CURRENT_SQL = """
SELECT s.*, ST_X(s.position::geometry) AS lon, ST_Y(s.position::geometry) AS lat, now() AS now
FROM app.scouter_state s WHERE s.user_id = %s FOR UPDATE"""

UPSERT_SQL = """
INSERT INTO app.scouter_state AS s (org_id, user_id, state, since, reason, source, device_id, shift_id, session_id,
    work_order_id, battery, position, position_source, last_fix_at, heartbeat_at, reported_at, rate_window,
    rate_count, event_at, updated_at)
VALUES (%(org)s, %(user)s, %(state)s, %(since)s, %(reason)s, %(source)s, %(device)s, %(shift)s, %(session)s, %(wo)s,
    %(battery)s, CASE WHEN %(lon)s::float8 IS NULL THEN NULL
                      ELSE ST_SetSRID(ST_MakePoint(%(lon)s, %(lat)s), 4326)::geography END,
    %(psource)s, %(fix_at)s, %(heartbeat)s, %(reported)s, %(rate_window)s, %(rate_count)s, %(event_at)s, now())
ON CONFLICT (org_id, user_id) DO UPDATE SET state = EXCLUDED.state, since = EXCLUDED.since, reason = EXCLUDED.reason,
    source = EXCLUDED.source, device_id = EXCLUDED.device_id, shift_id = EXCLUDED.shift_id,
    session_id = EXCLUDED.session_id, work_order_id = EXCLUDED.work_order_id, battery = EXCLUDED.battery,
    position = EXCLUDED.position, position_source = EXCLUDED.position_source, last_fix_at = EXCLUDED.last_fix_at,
    heartbeat_at = EXCLUDED.heartbeat_at, reported_at = EXCLUDED.reported_at, rate_window = EXCLUDED.rate_window,
    rate_count = EXCLUDED.rate_count, event_at = EXCLUDED.event_at, updated_at = now()
RETURNING s.*, ST_X(s.position::geometry) AS lon, ST_Y(s.position::geometry) AS lat"""

EVENT_SQL = """
INSERT INTO app.scouter_state_event (org_id, user_id, at, state, prev_state, reason, source, device_id, session_id,
    work_order_id, position, position_source)
SELECT org_id, user_id, %(at)s, state, %(prev)s, reason, source, device_id, session_id, work_order_id, position,
       position_source
FROM app.scouter_state WHERE user_id = %(user)s"""


def _iso(v: datetime | None) -> str | None:
    return v.isoformat() if v else None


def view(row: dict, applied: bool) -> dict[str, Any]:
    pos = None if row["lon"] is None else {"lat": row["lat"], "lon": row["lon"]}
    return {"state": row["state"], "since": _iso(row["since"]), "applied": applied,
            "position_source": row["position_source"], "position": pos, "last_fix_at": _iso(row["last_fix_at"]),
            "battery": row["battery"], "session_id": row["session_id"], "work_order_id": row["work_order_id"]}


async def current(conn, user_id: UUID | str) -> dict | None:
    """The scouter's row, locked for the rest of the transaction, with the transaction's `now`."""
    return await (await conn.execute(CURRENT_SQL, (user_id,))).fetchone()


async def waiting_check(conn, user_id: UUID | str) -> str | None:
    """The scouter's oldest session still waiting for their check (T7.5), if any."""
    row = await (await conn.execute(
        """SELECT v.session_id FROM app.session_verification v JOIN app.session s ON s.id = v.session_id
           WHERE v.user_id = %s AND v.submitted_at IS NULL AND v.due_at IS NOT NULL
             AND s.state = 'processing' AND s.stage = 'verify'
           ORDER BY v.created_at LIMIT 1""", (user_id,))).fetchone()
    return row["session_id"] if row else None


async def last_report_position(conn, user_id: UUID | str) -> tuple[float, float, datetime] | None:
    row = await (await conn.execute(
        """SELECT ST_X(geom::geometry) AS lon, ST_Y(geom::geometry) AS lat, created_at FROM app.report
           WHERE user_id = %s AND geom IS NOT NULL ORDER BY created_at DESC LIMIT 1""", (user_id,))).fetchone()
    return (row["lon"], row["lat"], row["created_at"]) if row else None


async def write(conn, org_id: UUID | str, user_id: UUID | str, cur: dict | None, now: datetime, **new: Any) -> dict:
    """Stores the scouter's row: `cur` (locked, or None) with `new` over it. A change of state is one history
    row and, throttled, one dashboard event. Returns the stored row."""
    old = dict(cur) if cur else {}
    row = {
        "state": new["state"], "reason": new.get("reason"), "source": new["source"],
        "device": new.get("device_id", old.get("device_id")), "shift": new.get("shift_id", old.get("shift_id")),
        "session": new.get("session_id"), "wo": new.get("work_order_id"),
        "battery": new.get("battery", old.get("battery")),
        "lon": new.get("lon", old.get("lon")), "lat": new.get("lat", old.get("lat")),
        "psource": new.get("position_source", old.get("position_source", "none")),
        "fix_at": new.get("last_fix_at", old.get("last_fix_at")),
        "heartbeat": new.get("heartbeat_at", old.get("heartbeat_at")),
        "reported": new.get("reported_at", old.get("reported_at")),
        "rate_window": new.get("rate_window", old.get("rate_window")),
        "rate_count": new.get("rate_count", old.get("rate_count", 0)),
        "event_at": old.get("event_at"),
    }
    if row["state"] == "off_shift":
        row["session"] = row["wo"] = None
    if row["lon"] is None:
        row["psource"] = "none"
    changed = cur is None or cur["state"] != row["state"]
    at = new.get("at", now)
    row["since"] = at if changed else cur["since"]
    announce_now = changed and (row["event_at"] is None or (now - row["event_at"]).total_seconds() >= EVENT_EVERY_S)
    if announce_now:
        row["event_at"] = now
    stored = await (await conn.execute(UPSERT_SQL, {"org": org_id, "user": user_id, **row})).fetchone()
    if changed:
        await conn.execute(EVENT_SQL, {"at": at, "prev": cur["state"] if cur else None, "user": user_id})
        if announce_now:
            await emit(conn, org_id, "dashboard", "scouter_state")
            await feed.scouter_state(conn, org_id, user_id)   # T7.14: one item per announcement
        else:   # one trailing event at the window's end carries this change (and any after it)
            await jobqueue.enqueue(conn, "fv:scouter_state_event", queue="notify",
                                   at=row["event_at"] + timedelta(seconds=EVENT_EVERY_S),
                                   args={"org_id": str(org_id), "user_id": str(user_id)},
                                   key=f"scouter-state:{org_id}:{user_id}")
    return stored


@jobqueue.tasks.task(name="scouter_state_event", queue="notify")
async def scouter_state_event(org_id: str, user_id: str) -> None:
    res = jobqueue.resources()
    async with res.db.tx(UUID(org_id)) as conn:
        await conn.execute("UPDATE app.scouter_state SET event_at = now() WHERE user_id = %s", (user_id,))
        await emit(conn, org_id, "dashboard", "scouter_state")
        await feed.scouter_state(conn, org_id, user_id)   # T7.14


# ---- the phone ---------------------------------------------------------------------------------


@router.put("/devices/{id}/state", operation_id="putScouterState")
async def put_state(id: Annotated[str, Path(min_length=1, max_length=64)], request: Request,
                    p: Principal = Depends(require(READ)), database: Database = Depends(db)):
    from .devices import own_device_or_404
    from .faults import parse
    from .sessions import read_json

    body: StateReport = parse(StateReport, await read_json(request, 8 * 1024))
    async with database.as_principal(p, request.state.request_id) as conn:
        did = await own_device_or_404(conn, p, id)
        cur = await current(conn, p.user_id)
        now = cur["now"] if cur else (await (await conn.execute("SELECT now() AS now")).fetchone())["now"]
        if body.at > now + FUTURE_SLACK:
            raise ApiError(422, "at_in_future", "`at` is more than 5 minutes ahead of the server's clock")
        if cur is not None and cur["reported_at"] is not None and body.at <= cur["reported_at"]:
            return JSONResponse(view(cur, applied=False))   # a replay, or older than what is stored
        window, count = (cur["rate_window"], cur["rate_count"]) if cur else (None, 0)
        if window is None or (now - window).total_seconds() >= 60:
            window, count = now, 0
        if count >= RATE_PER_MIN:
            wait = max(1, math.ceil(60 - (now - window).total_seconds()))
            raise ApiError(429, "rate_limited", f"at most {RATE_PER_MIN} state reports a minute",
                           headers={"Retry-After": str(wait)})
        new: dict[str, Any] = {
            "state": body.state, "at": body.at, "reason": body.reason, "source": "device", "device_id": did,
            "session_id": body.session_id, "work_order_id": body.work_order_id,
            "heartbeat_at": now, "reported_at": body.at, "rate_window": window, "rate_count": count + 1}
        for k in ("battery", "shift_id"):   # left out: what was stored stands
            if getattr(body, k) is not None:
                new[k] = getattr(body, k)
        if body.state == "available":
            waiting = await waiting_check(conn, p.user_id)
            if waiting is not None:
                new.update(state="verifying", session_id=waiting, reason="transcript_waiting")
            elif cur is not None and cur["source"] == "server" and cur["state"] in SERVER_HELD:
                new.update(state=cur["state"], source="server", reason=cur["reason"],
                           session_id=cur["session_id"], work_order_id=cur["work_order_id"])
        eff = await config.effective_for(conn, p, did)
        if eff.settings["live_positions"] and body.position is not None:
            new.update(lon=body.position.lon, lat=body.position.lat, position_source="live",
                       last_fix_at=body.position.fix_at or body.at)
        else:   # D1 off: the phone's fix is never stored; the scouter is where they last reported
            last = await last_report_position(conn, p.user_id)
            if last is None:
                new.update(lon=None, lat=None, position_source="none", last_fix_at=None)
            else:
                new.update(lon=last[0], lat=last[1], position_source="last_report", last_fix_at=last[2])
        row = await write(conn, p.org_id, p.user_id, cur, now, **new)
    return JSONResponse(view(row, applied=True))


# ---- the server's own moves --------------------------------------------------------------------


async def server_move(conn, org_id: UUID | str, user_id: UUID | str, state: str, *, when: frozenset[str],
                      reason: str, session_id: str | None = None, work_order_id: str | None = None) -> bool:
    """Moves a scouter who is in one of `when` to `state`, in the caller's transaction. A scouter with no row
    (their phone never reported) or in another state is left alone. Returns whether it moved them."""
    cur = await current(conn, user_id)
    if cur is None or cur["state"] not in when:
        return False
    await write(conn, org_id, user_id, cur, cur["now"], state=state, source="server", reason=reason,
                session_id=session_id, work_order_id=work_order_id)
    return True


async def settle(conn, org_id: UUID | str, user_id: UUID | str, *, when: frozenset[str], reason: str,
                 session_id: str | None = None, work_order_id: str | None = None) -> bool:
    """What a scouter goes back to when a check or a job is over: `verifying` while another transcript waits
    for them, else `available`. Only if they are in `when` and still on that session or work order."""
    cur = await current(conn, user_id)
    if cur is None or cur["state"] not in when:
        return False
    if session_id is not None and cur["session_id"] != session_id:
        return False
    if work_order_id is not None and cur["work_order_id"] != work_order_id:
        return False
    waiting = await waiting_check(conn, user_id)
    if waiting is not None:
        state, sid, why = "verifying", waiting, "transcript_waiting"
    else:
        state, sid, why = "available", None, reason
    await write(conn, org_id, user_id, cur, cur["now"], state=state, source="server", reason=why, session_id=sid)
    return True


async def transcript_waiting(conn, org_id: UUID | str, user_id: UUID | str, session_id: str) -> None:
    """T7.5: a transcript now waits for its scouter's check."""
    await server_move(conn, org_id, user_id, "verifying", when=frozenset({"available"}), reason="transcript_waiting",
                      session_id=session_id)


async def transcript_done(conn, org_id: UUID | str, user_id: UUID | str, session_id: str, reason: str) -> None:
    """The check came, or its wait ran out."""
    await settle(conn, org_id, user_id, when=frozenset({"verifying"}), reason=reason, session_id=session_id)


async def work_order_moved(conn, org_id: UUID | str, actor: UUID | str, actor_on_crew: bool, wo_id: str,
                           status: str, crew_members: list, former_members: list = ()) -> None:
    """A work order changed status or crew (operations.update_work_order). `in_progress` by one of its crew:
    that scouter is on the job. Done with it (`complete`, `cancelled`, back to `open`): everyone on it goes back
    to available; so does the crew it was taken from."""
    if status == "in_progress" and actor_on_crew:
        await server_move(conn, org_id, actor, "on_job",
                          when=frozenset({"available", "verifying", "en_route", "unavailable"}),
                          reason="work_order_in_progress", work_order_id=wo_id)
    done = status in ("complete", "cancelled", "open")
    reason = "work_order_" + (status if done else "reassigned")
    users = list(dict.fromkeys(str(u) for u in [*(crew_members if done else ()), *former_members]))
    if str(actor) in users:   # the caller's own row, now
        users.remove(str(actor))
        await settle(conn, org_id, actor, when=SERVER_HELD, reason=reason, work_order_id=wo_id)
    if users:   # a field worker can't see their crew mates' rows (RLS): the worker settles them, as the system
        await jobqueue.enqueue(conn, "fv:scouter_settle", queue="notify",
                               args={"org_id": str(org_id), "user_ids": users, "work_order_id": wo_id, "reason": reason})


@jobqueue.tasks.task(name="scouter_settle", queue="notify")
async def scouter_settle(org_id: str, user_ids: list[str], work_order_id: str, reason: str) -> None:
    res = jobqueue.resources()
    async with res.db.tx(UUID(org_id)) as conn:
        for u in user_ids:
            await settle(conn, org_id, u, when=SERVER_HELD, reason=reason, work_order_id=work_order_id)
