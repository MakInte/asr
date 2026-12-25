"""Storm events, crews and work orders (plan 3.3, T6.19), and the user list the dashboard assigns from.

* Storm events: a supervisor opens one (`exercise: true` for a drill, plan 6.8) and closes it.
* Crews: named, optionally for one storm event, with members; a user is on one crew at a time (a new
  membership ends the old one). `GET /crews/mine` is the phone's "my crew".
* Work orders: made from one or more faults, assigned to a crew, with an ETR that stays internal (nothing
  is sent to an OMS). Every change is a revision (`app.entity_revision`): the ETR's history is there. A
  supervisor creates, assigns, sets ETR and priority, cancels; the assigned crew's members move it to
  `in_progress` and `complete`. Field workers see their own crew's work orders only.
  Assigning moves its `reported` faults to `assigned` (each with a fault revision).

Changes send a `work_order` event to dashboards and to the crew's members (no content, 12 R10).
"""

from __future__ import annotations

import hashlib
from datetime import datetime
from typing import Annotated, Any, Literal
from uuid import UUID

from fastapi import APIRouter, Depends, Header, Path, Query, Request
from fastapi.responses import JSONResponse
from pydantic import Field

from . import audit, feed, scouterstate
from .access import allows, permit
from .db import Principal
from .events import emit, emit_both
from .faults import _Closed, parse
from .problems import ApiError, not_found
from .report_store import etag
from .sessions import read_json

router = APIRouter(tags=["operations"])

STM = r"^stm_[0-9a-f]{32}$"
CRW = r"^crw_[0-9a-f]{32}$"
WO = r"^wo_[0-9a-f]{32}$"
FLT = r"^flt_[0-9a-f]{32}$"
StormId = Annotated[str, Path(pattern=STM)]
CrewId = Annotated[str, Path(pattern=CRW)]
WoId = Annotated[str, Path(pattern=WO)]

# work order status → the statuses it may move to, and who may (plan 3.3)
MOVES: dict[str, dict[str, str]] = {
    "open": {"assigned": "work_order.manage", "cancelled": "work_order.manage"},
    "assigned": {"in_progress": "work_order.progress", "open": "work_order.manage", "cancelled": "work_order.manage"},
    "in_progress": {"complete": "work_order.progress", "assigned": "work_order.manage",
                    "cancelled": "work_order.manage"},
    "complete": {},
    "cancelled": {},
}


def _iso(v: datetime | None) -> str | None:
    return v.isoformat() if v else None


def _sha(raw: Any) -> bytes:
    from .digest import jcs

    return hashlib.sha256(jcs(raw)).digest()


async def revision(conn, org_id, entity: str, entity_id: str, version: int, actor, changes: dict,
                   sha: bytes | None = None) -> None:
    await conn.execute(
        """INSERT INTO app.entity_revision (org_id, entity, entity_id, version, actor, changes, request_sha256)
           VALUES (%s, %s, %s, %s, %s, %s, %s)""",
        (org_id, entity, entity_id, version, actor, _json(changes), sha))


def _json(v):
    from psycopg.types.json import Jsonb

    return Jsonb(v)


def _match(if_match: str | None, version: int) -> None:
    if if_match is None:
        raise ApiError(428, "precondition_required", "send If-Match with the version you saw")
    if if_match != etag(version):
        raise ApiError(412, "precondition_failed", "it changed since you fetched it; fetch it again")


# ---- users --------------------------------------------------------------------------------------


@router.get("/users", operation_id="listUsers")
async def list_users(request: Request, p: Principal = Depends(permit("user.read"))):
    """The org's people, for assigning crews: name, roles, status and current crew."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            """SELECT u.id, u.display_name, u.roles, u.status, m.crew_id, m.lead FROM app.app_user u
               LEFT JOIN app.crew_member m ON m.user_id = u.id AND m.left_at IS NULL
               ORDER BY u.display_name, u.id""")).fetchall()
    return {"users": [{"id": str(r["id"]), "display_name": r["display_name"], "roles": r["roles"],
                       "status": r["status"], "crew_id": r["crew_id"], "lead": bool(r["lead"])} for r in rows]}


@router.get("/work-functions", operation_id="listWorkFunctions")
async def list_work_functions(request: Request, p: Principal = Depends(permit("user.read"))):
    """The codes a guide or an enrollment code can name. They are added with `fieldvoice-admin`."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute("SELECT code, name FROM app.work_function ORDER BY name, code")).fetchall()
    return {"work_functions": [{"code": r["code"], "name": r["name"]} for r in rows]}


# ---- storm events -------------------------------------------------------------------------------


class StormBody(_Closed):
    name: Annotated[str, Field(min_length=1, max_length=100)]
    exercise: bool = False


STORM_COLS = "id, version, name, status, exercise, started_at, ended_at, created_by, created_at, updated_at"


def storm_view(r) -> dict:
    return {"id": r["id"], "version": r["version"], "name": r["name"], "status": r["status"],
            "exercise": r["exercise"], "started_at": _iso(r["started_at"]), "ended_at": _iso(r["ended_at"]),
            "created_by": str(r["created_by"]) if r["created_by"] else None, "updated_at": _iso(r["updated_at"])}


@router.post("/storm-events", operation_id="createStormEvent")
async def create_storm(request: Request, p: Principal = Depends(permit("storm.manage"))):
    raw = await read_json(request, 4096)
    body: StormBody = parse(StormBody, raw)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(
            f"INSERT INTO app.storm_event (org_id, name, exercise, created_by) VALUES (%s, %s, %s, %s) "
            f"RETURNING {STORM_COLS}", (p.org_id, body.name, body.exercise, p.user_id))).fetchone()
        await revision(conn, p.org_id, "storm_event", row["id"], 1, p.user_id,
                       {"name": [None, body.name], "exercise": [None, body.exercise]}, _sha(raw))
        await audit.record(conn, p.org_id, str(p.user_id), "storm_event.opened", row["id"],
                           {"exercise": body.exercise}, request.state.request_id)
    return JSONResponse(storm_view(row), status_code=201, headers={"ETag": etag(row["version"])})


@router.get("/storm-events", operation_id="listStormEvents")
async def list_storms(request: Request, p: Principal = Depends(permit("storm.read")),
                      status: Literal["active", "closed"] | None = None):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            f"SELECT {STORM_COLS} FROM app.storm_event WHERE %s::text IS NULL OR status = %s "
            "ORDER BY started_at DESC LIMIT 200", (status, status))).fetchall()
    return {"storm_events": [storm_view(r) for r in rows]}


@router.get("/storm-events/{storm_id}", operation_id="getStormEvent")
async def get_storm(storm_id: StormId, request: Request, p: Principal = Depends(permit("storm.read"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(f"SELECT {STORM_COLS} FROM app.storm_event WHERE id = %s",
                                        (storm_id,))).fetchone()
    if row is None:
        raise not_found("no such storm event")
    return JSONResponse(storm_view(row), headers={"ETag": etag(row["version"])})


@router.post("/storm-events/{storm_id}/closure", operation_id="closeStormEvent")
async def close_storm(storm_id: StormId, request: Request, p: Principal = Depends(permit("storm.manage")),
                      if_match: Annotated[str | None, Header()] = None):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(f"SELECT {STORM_COLS} FROM app.storm_event WHERE id = %s FOR UPDATE",
                                        (storm_id,))).fetchone()
        if row is None:
            raise not_found("no such storm event")
        _match(if_match, row["version"])
        if row["status"] == "closed":
            raise ApiError(409, "invalid_transition", "the storm event is already closed")
        row = await (await conn.execute(
            f"UPDATE app.storm_event SET status = 'closed', ended_at = now(), version = version + 1, "
            f"updated_at = now() WHERE id = %s RETURNING {STORM_COLS}", (storm_id,))).fetchone()
        await revision(conn, p.org_id, "storm_event", storm_id, row["version"], p.user_id,
                       {"status": ["active", "closed"]})
        await audit.record(conn, p.org_id, str(p.user_id), "storm_event.closed", storm_id, None,
                           request.state.request_id)
    return JSONResponse(storm_view(row), headers={"ETag": etag(row["version"])})


# ---- crews --------------------------------------------------------------------------------------


class CrewBody(_Closed):
    name: Annotated[str, Field(min_length=1, max_length=100)]
    storm_event_id: Annotated[str, Field(pattern=STM)] | None = None
    work_function: Annotated[str, Field(max_length=64)] | None = None
    territory_id: Annotated[str, Field(max_length=64)] | None = None
    mutual_aid: bool = False


class MemberBody(_Closed):
    lead: bool = False


async def crew_view(conn, crew: dict) -> dict:
    members = await (await conn.execute(
        """SELECT m.user_id, u.display_name, m.lead, m.joined_at FROM app.crew_member m
           JOIN app.app_user u ON u.id = m.user_id WHERE m.crew_id = %s AND m.left_at IS NULL
           ORDER BY m.lead DESC, u.display_name""", (crew["id"],))).fetchall()
    return {"id": crew["id"], "name": crew["name"], "storm_event_id": crew["storm_event_id"],
            "work_function": crew["work_function"], "territory_id": crew["territory_id"],
            "mutual_aid": crew["mutual_aid"], "active": crew["active"],
            "members": [{"user_id": str(m["user_id"]), "display_name": m["display_name"], "lead": m["lead"],
                         "joined_at": _iso(m["joined_at"])} for m in members]}


async def _crew(conn, crew_id: str) -> dict:
    row = await (await conn.execute("SELECT * FROM app.crew WHERE id = %s", (crew_id,))).fetchone()
    if row is None:
        raise not_found("no such crew")
    return row


@router.post("/crews", operation_id="createCrew")
async def create_crew(request: Request, p: Principal = Depends(permit("crew.manage"))):
    body: CrewBody = parse(CrewBody, await read_json(request, 4096))
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        try:
            row = await (await conn.execute(
                """INSERT INTO app.crew (org_id, name, storm_event_id, work_function, territory_id, mutual_aid)
                   VALUES (%s, %s, %s, %s, %s, %s) RETURNING *""",
                (p.org_id, body.name, body.storm_event_id, body.work_function, body.territory_id,
                 body.mutual_aid))).fetchone()
        except Exception as e:  # noqa: BLE001 - a foreign key: an unknown storm, work function or territory
            if getattr(e, "sqlstate", None) == "23503":
                raise ApiError(422, "unknown_reference", "no such storm event, work function or territory") from None
            raise
        await audit.record(conn, p.org_id, str(p.user_id), "crew.created", row["id"], {"name": body.name},
                           request.state.request_id)
        out = await crew_view(conn, row)
    return JSONResponse(out, status_code=201)


@router.get("/crews", operation_id="listCrews")
async def list_crews(request: Request, p: Principal = Depends(permit("crew.read")),
                     storm_event_id: Annotated[str | None, Query(pattern=STM)] = None, include_inactive: bool = False):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            "SELECT * FROM app.crew WHERE (%s::text IS NULL OR storm_event_id = %s) AND (%s OR active) "
            "ORDER BY name LIMIT 1000", (storm_event_id, storm_event_id, include_inactive))).fetchall()
        return {"crews": [await crew_view(conn, r) for r in rows]}


@router.get("/crews/mine", operation_id="getMyCrew")
async def my_crew(request: Request, p: Principal = Depends(permit("crew.read"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(
            "SELECT c.* FROM app.crew c JOIN app.crew_member m ON m.crew_id = c.id "
            "WHERE m.user_id = %s AND m.left_at IS NULL", (p.user_id,))).fetchone()
        if row is None:
            raise not_found("you are not on a crew")
        return await crew_view(conn, row)


@router.get("/crews/{crew_id}", operation_id="getCrew")
async def get_crew(crew_id: CrewId, request: Request, p: Principal = Depends(permit("crew.read"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        return await crew_view(conn, await _crew(conn, crew_id))


@router.put("/crews/{crew_id}/members/{user_id}", operation_id="putCrewMember")
async def put_member(crew_id: CrewId, user_id: UUID, request: Request, p: Principal = Depends(permit("crew.manage"))):
    raw = await read_json(request, 1024) if int(request.headers.get("content-length") or 0) else {}
    body: MemberBody = parse(MemberBody, raw)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        crew = await _crew(conn, crew_id)
        if await (await conn.execute("SELECT 1 FROM app.app_user WHERE id = %s", (user_id,))).fetchone() is None:
            raise not_found("no such user")
        cur = await (await conn.execute(
            "SELECT crew_id, lead FROM app.crew_member WHERE user_id = %s AND left_at IS NULL FOR UPDATE",
            (user_id,))).fetchone()
        if cur is not None and cur["crew_id"] == crew_id:
            await conn.execute("UPDATE app.crew_member SET lead = %s WHERE user_id = %s AND left_at IS NULL",
                               (body.lead, user_id))
        else:
            if cur is not None:   # one crew at a time: moving ends the old membership
                await conn.execute("UPDATE app.crew_member SET left_at = now() WHERE user_id = %s AND left_at IS NULL",
                                   (user_id,))
            await conn.execute("INSERT INTO app.crew_member (org_id, crew_id, user_id, lead) VALUES (%s, %s, %s, %s)",
                               (p.org_id, crew_id, user_id, body.lead))
        await audit.record(conn, p.org_id, str(p.user_id), "crew.member_set", crew_id,
                           {"user_id": str(user_id), "lead": body.lead,
                            "moved_from": cur["crew_id"] if cur and cur["crew_id"] != crew_id else None},
                           request.state.request_id)
        await emit(conn, p.org_id, "device", "work_order", user_id=user_id)
        return await crew_view(conn, crew)


@router.delete("/crews/{crew_id}/members/{user_id}", operation_id="deleteCrewMember")
async def delete_member(crew_id: CrewId, user_id: UUID, request: Request, p: Principal = Depends(permit("crew.manage"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        crew = await _crew(conn, crew_id)
        cur = await conn.execute("UPDATE app.crew_member SET left_at = now() WHERE crew_id = %s AND user_id = %s "
                                 "AND left_at IS NULL", (crew_id, user_id))
        if cur.rowcount == 0:
            raise not_found("not a current member of this crew")
        await audit.record(conn, p.org_id, str(p.user_id), "crew.member_left", crew_id, {"user_id": str(user_id)},
                           request.state.request_id)
        await emit(conn, p.org_id, "device", "work_order", user_id=user_id)
        return await crew_view(conn, crew)


# ---- work orders --------------------------------------------------------------------------------


class WorkOrderBody(_Closed):
    flag_ids: Annotated[list[Annotated[str, Field(pattern=FLT)]], Field(min_length=1, max_length=50)]
    storm_event_id: Annotated[str, Field(pattern=STM)] | None = None
    crew_id: Annotated[str, Field(pattern=CRW)] | None = None
    priority: Annotated[int, Field(ge=1, le=5)] = 3
    etr: datetime | None = None
    note: Annotated[str, Field(max_length=1000)] | None = None


class WorkOrderPatch(_Closed):
    crew_id: Annotated[str, Field(pattern=CRW)] | None = None
    status: Literal["open", "assigned", "in_progress", "complete", "cancelled"] | None = None
    etr: datetime | None = None
    clear_etr: bool = False
    priority: Annotated[int, Field(ge=1, le=5)] | None = None
    note: Annotated[str, Field(max_length=1000)] | None = None
    add_flag_ids: Annotated[list[Annotated[str, Field(pattern=FLT)]], Field(max_length=50)] = []
    reason: Annotated[str, Field(max_length=500)] | None = None


WO_COLS = "id, version, storm_event_id, crew_id, status, priority, etr, note, created_by, created_at, updated_at"


async def wo_view(conn, row: dict, history: bool = False) -> dict:
    flags = await (await conn.execute(
        """SELECT f.id, f.hazard_type, f.severity, f.status, ST_X(f.geom::geometry) AS lon, ST_Y(f.geom::geometry) AS lat
           FROM app.work_order_flag w JOIN app.hazard_flag f ON f.id = w.flag_id
           WHERE w.work_order_id = %s ORDER BY f.created_at""", (row["id"],))).fetchall()
    out = {"id": row["id"], "version": row["version"], "storm_event_id": row["storm_event_id"],
           "crew_id": row["crew_id"], "status": row["status"], "priority": row["priority"], "etr": _iso(row["etr"]),
           "note": row["note"], "created_by": str(row["created_by"]), "created_at": _iso(row["created_at"]),
           "updated_at": _iso(row["updated_at"]),
           "flags": [{"id": f["id"], "hazard_type": f["hazard_type"], "severity": f["severity"], "status": f["status"],
                      "point": {"type": "Point", "coordinates": [f["lon"], f["lat"]]}} for f in flags]}
    if history:
        revs = await (await conn.execute(
            "SELECT version, actor, changes, created_at FROM app.entity_revision WHERE entity = 'work_order' "
            "AND entity_id = %s ORDER BY version", (row["id"],))).fetchall()
        out["revisions"] = [{"version": r["version"], "actor": str(r["actor"]) if r["actor"] else None,
                             "changes": r["changes"], "at": _iso(r["created_at"])} for r in revs]
    return out


async def _members(conn, crew_id: str | None) -> list:
    if crew_id is None:
        return []
    rows = await (await conn.execute("SELECT user_id FROM app.crew_member WHERE crew_id = %s AND left_at IS NULL",
                                     (crew_id,))).fetchall()
    return [r["user_id"] for r in rows]


async def _announce(conn, org_id, *crew_ids: str | None) -> None:
    await emit(conn, org_id, "dashboard", "work_order")
    users = {u for c in crew_ids for u in await _members(conn, c)}
    for u in users:
        await emit(conn, org_id, "device", "work_order", user_id=u, high=True)


async def _assign_flags(conn, p: Principal, flag_ids: list[str], sha: bytes) -> None:
    """`reported` faults of a work order that gets a crew become `assigned` (a fault revision each)."""
    rows = await (await conn.execute(
        "SELECT id, version FROM app.hazard_flag WHERE id = ANY(%s) AND status = 'reported' FOR UPDATE",
        (flag_ids,))).fetchall()
    for f in rows:
        await conn.execute("UPDATE app.hazard_flag SET status = 'assigned', version = version + 1, updated_at = now() "
                           "WHERE id = %s", (f["id"],))
        await conn.execute(
            """INSERT INTO app.hazard_flag_revision (org_id, flag_id, version, from_status, to_status, actor, note,
                                                     request_sha256)
               VALUES (%s, %s, %s, 'reported', 'assigned', %s, 'assigned with a work order', %s)""",
            (p.org_id, f["id"], f["version"] + 1, p.user_id, sha))
        await feed.fault_changed(conn, p.org_id, f["id"], p.user_id, "assigned with a work order",
                                 from_status="reported")   # T7.14
    if rows:
        await emit_both(conn, p.org_id, "hazard_flag")


async def _check_flags(conn, flag_ids: list[str]) -> None:
    found = await (await conn.execute("SELECT id FROM app.hazard_flag WHERE id = ANY(%s)", (flag_ids,))).fetchall()
    missing = sorted(set(flag_ids) - {r["id"] for r in found})
    if missing:
        raise ApiError(422, "unknown_flag", f"no such fault: {', '.join(missing)}")


async def _check_crew(conn, crew_id: str) -> None:
    row = await (await conn.execute("SELECT active FROM app.crew WHERE id = %s", (crew_id,))).fetchone()
    if row is None or not row["active"]:
        raise ApiError(422, "unknown_crew", "no such active crew")


@router.post("/work-orders", operation_id="createWorkOrder")
async def create_work_order(request: Request, p: Principal = Depends(permit("work_order.manage"))):
    raw = await read_json(request, 16 * 1024)
    body: WorkOrderBody = parse(WorkOrderBody, raw)
    sha = _sha(raw)
    flag_ids = list(dict.fromkeys(body.flag_ids))
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        await _check_flags(conn, flag_ids)
        if body.crew_id:
            await _check_crew(conn, body.crew_id)
        row = await (await conn.execute(
            f"""INSERT INTO app.work_order (org_id, storm_event_id, crew_id, status, priority, etr, note, created_by)
                VALUES (%s, %s, %s, %s, %s, %s, %s, %s) RETURNING {WO_COLS}""",
            (p.org_id, body.storm_event_id, body.crew_id, "assigned" if body.crew_id else "open", body.priority,
             body.etr, body.note, p.user_id))).fetchone()
        for f in flag_ids:
            await conn.execute("INSERT INTO app.work_order_flag (org_id, work_order_id, flag_id) VALUES (%s, %s, %s)",
                               (p.org_id, row["id"], f))
        await revision(conn, p.org_id, "work_order", row["id"], 1, p.user_id, {
            "status": [None, row["status"]], "crew_id": [None, body.crew_id], "etr": [None, _iso(body.etr)],
            "priority": [None, body.priority], "flag_ids": [None, flag_ids]}, sha)
        if body.crew_id:
            await _assign_flags(conn, p, flag_ids, sha)
        await audit.record(conn, p.org_id, str(p.user_id), "work_order.created", row["id"],
                           {"flags": len(flag_ids), "crew_id": body.crew_id}, request.state.request_id)
        await _announce(conn, p.org_id, body.crew_id)
        out = await wo_view(conn, row, history=True)
    return JSONResponse(out, status_code=201, headers={"ETag": etag(row["version"])})


async def _my_crew(conn, p: Principal) -> str | None:
    row = await (await conn.execute("SELECT crew_id FROM app.crew_member WHERE user_id = %s AND left_at IS NULL",
                                    (p.user_id,))).fetchone()
    return row["crew_id"] if row else None


def _oversees(p: Principal) -> bool:
    return allows(p.roles, "work_order.read_all")


@router.get("/work-orders", operation_id="listWorkOrders")
async def list_work_orders(request: Request, p: Principal = Depends(permit("work_order.read")),
                           status: Literal["open", "assigned", "in_progress", "complete", "cancelled"] | None = None,
                           crew_id: Annotated[str | None, Query(pattern=CRW)] = None,
                           storm_event_id: Annotated[str | None, Query(pattern=STM)] = None,
                           flag_id: Annotated[str | None, Query(pattern=FLT)] = None):
    """Field workers get their own crew's only; others filter as they like."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        if not _oversees(p):
            mine = await _my_crew(conn, p)
            if mine is None:
                return {"work_orders": []}
            crew_id = mine
        rows = await (await conn.execute(
            f"""SELECT {WO_COLS} FROM app.work_order w
                WHERE (%(status)s::text IS NULL OR status = %(status)s) AND (%(crew)s::text IS NULL OR crew_id = %(crew)s)
                  AND (%(storm)s::text IS NULL OR storm_event_id = %(storm)s)
                  AND (%(flag)s::text IS NULL OR EXISTS (SELECT 1 FROM app.work_order_flag x
                                                         WHERE x.work_order_id = w.id AND x.flag_id = %(flag)s))
                ORDER BY priority, created_at LIMIT 1000""",
            {"status": status, "crew": crew_id, "storm": storm_event_id, "flag": flag_id})).fetchall()
        return {"work_orders": [await wo_view(conn, r) for r in rows]}


async def _load_wo(conn, p: Principal, wo_id: str, lock: bool = False) -> dict:
    row = await (await conn.execute(f"SELECT {WO_COLS} FROM app.work_order WHERE id = %s" + (" FOR UPDATE" if lock else ""),
                                    (wo_id,))).fetchone()
    if row is None or (not _oversees(p) and row["crew_id"] != await _my_crew(conn, p)):
        raise not_found("no such work order")
    return row


@router.get("/work-orders/{wo_id}", operation_id="getWorkOrder")
async def get_work_order(wo_id: WoId, request: Request, p: Principal = Depends(permit("work_order.read"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await _load_wo(conn, p, wo_id)
        out = await wo_view(conn, row, history=True)
    return JSONResponse(out, headers={"ETag": etag(row["version"])})


@router.patch("/work-orders/{wo_id}", operation_id="updateWorkOrder")
async def update_work_order(wo_id: WoId, request: Request, p: Principal = Depends(permit("work_order.read")),
                            if_match: Annotated[str | None, Header()] = None):
    """Assign, reassign, move, set or clear the ETR, reprioritize, add faults. Each change is checked
    against the caller: crews only move their own work order to `in_progress` and `complete`, and set or
    clear its ETR while it is still open (APP-GDE-2)."""
    raw = await read_json(request, 16 * 1024)
    body: WorkOrderPatch = parse(WorkOrderPatch, raw)
    sha = _sha(raw)
    manager = allows(p.roles, "work_order.manage")
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await _load_wo(conn, p, wo_id, lock=True)
        _match(if_match, row["version"])
        changes: dict[str, list] = {}
        new = dict(row)
        managerial = (body.crew_id is not None or body.priority is not None or body.add_flag_ids
                      or body.note is not None)
        if managerial and not manager:
            raise ApiError(403, "forbidden", "only a supervisor or admin changes crew, priority, note or faults")
        # APP-GDE-2 (T6.19): the crew or a supervisor sets the ETR; a crew only on its own, open work order.
        if (body.etr is not None or body.clear_etr) and not manager:
            if not allows(p.roles, "work_order.progress") or await _my_crew(conn, p) != row["crew_id"]:
                raise ApiError(403, "forbidden", "only the assigned crew or a supervisor sets this ETR")
            if row["status"] in ("complete", "cancelled"):
                raise ApiError(409, "invalid_transition", f"this work order is {row['status']}")
        if body.crew_id is not None and body.crew_id != row["crew_id"]:
            await _check_crew(conn, body.crew_id)
            new["crew_id"] = body.crew_id
            if row["status"] == "open" and body.status is None:
                new["status"] = "assigned"
        if body.status is not None and body.status != row["status"]:
            need = MOVES[row["status"]].get(body.status)
            if need is None:
                raise ApiError(409, "invalid_transition", f"a work order can't go from {row['status']} to {body.status}")
            if not allows(p.roles, need):
                raise ApiError(403, "forbidden", f"your role can't move a work order to {body.status}")
            if need == "work_order.progress" and not manager and await _my_crew(conn, p) != row["crew_id"]:
                raise ApiError(403, "forbidden", "only the assigned crew moves its work order")
            new["status"] = body.status
            if body.status == "open":
                new["crew_id"] = None
        if new["status"] not in ("open", "cancelled") and new["crew_id"] is None:
            raise ApiError(409, "invalid_transition", "assign a crew first")
        if body.clear_etr:
            new["etr"] = None
        elif body.etr is not None:
            new["etr"] = body.etr
        if body.priority is not None:
            new["priority"] = body.priority
        if body.note is not None:
            new["note"] = body.note
        for k in ("crew_id", "status", "etr", "priority", "note"):
            old_v, new_v = row[k], new[k]
            if (_iso(old_v) if isinstance(old_v, datetime) else old_v) != (_iso(new_v) if isinstance(new_v, datetime) else new_v):
                changes[k] = [_iso(old_v) if isinstance(old_v, datetime) else old_v,
                              _iso(new_v) if isinstance(new_v, datetime) else new_v]
        added = []
        if body.add_flag_ids:
            await _check_flags(conn, body.add_flag_ids)
            for f in dict.fromkeys(body.add_flag_ids):
                cur = await conn.execute("INSERT INTO app.work_order_flag (org_id, work_order_id, flag_id) "
                                         "VALUES (%s, %s, %s) ON CONFLICT DO NOTHING", (p.org_id, wo_id, f))
                if cur.rowcount:
                    added.append(f)
            if added:
                changes["flag_ids"] = [None, added]
        if not changes:
            return JSONResponse(await wo_view(conn, row, history=True), headers={"ETag": etag(row["version"])})
        if body.reason:
            changes["reason"] = [None, body.reason]
        row = await (await conn.execute(
            f"""UPDATE app.work_order SET crew_id = %s, status = %s, etr = %s, priority = %s, note = %s,
                    version = version + 1, updated_at = now() WHERE id = %s RETURNING {WO_COLS}""",
            (new["crew_id"], new["status"], new["etr"], new["priority"], new["note"], wo_id))).fetchone()
        await revision(conn, p.org_id, "work_order", wo_id, row["version"], p.user_id, changes, sha)
        if row["crew_id"] and row["status"] == "assigned":
            ids = [r["flag_id"] for r in await (await conn.execute(
                "SELECT flag_id FROM app.work_order_flag WHERE work_order_id = %s", (wo_id,))).fetchall()]
            await _assign_flags(conn, p, ids, sha)
        await audit.record(conn, p.org_id, str(p.user_id), "work_order.changed", wo_id, {"fields": sorted(changes)},
                           request.state.request_id)
        # T7.11: the crew's scouters are on it, or free again (also the crew it was taken from)
        old_crew = changes["crew_id"][0] if "crew_id" in changes else None
        if "status" in changes or old_crew:
            await scouterstate.work_order_moved(
                conn, p.org_id, p.user_id, row["crew_id"] is not None and await _my_crew(conn, p) == row["crew_id"],
                wo_id, row["status"], await _members(conn, row["crew_id"]), await _members(conn, old_crew))
        await _announce(conn, p.org_id, row["crew_id"], changes.get("crew_id", [None])[0])
        out = await wo_view(conn, row, history=True)
    return JSONResponse(out, headers={"ETag": etag(row["version"])})
