"""Break-glass access (plan 5.5, SRV-SEC-6, 11 §7.10): a role for a while, approved by a second person.

* `POST /break-glass`: any user asks for a role they don't have, with a reason and how many minutes
  (5–240). One open request or live grant per user at a time.
* `POST /break-glass/{id}/decision`: an admin other than the requester approves or denies it, having signed
  in within `step_up_max_age_s` (`deps.fresh_sign_in`). The database refuses a requester's own decision too.
  A request nobody decides within `PENDING_MINUTES` lapses.
* While approved, unrevoked and before `expires_at`, `access.permit` lets the grantee do what the role may
  and writes a `break_glass.used` event (grant, action, method, path) for every such request, so each use is
  flagged in the tenant's audit chain. The role reaches row-level security too (it is in the transaction's
  roles). Only routes behind `permit` honour it, and a grant can't decide grants, set legal holds or change
  retention (`refuse_break_glass`).
* `POST /break-glass/{id}/revocation`: the grantee or an admin ends it early.
* `close_lapsed` (every 5 minutes, per org) writes `break_glass.expired` and `break_glass.lapsed` events, so
  the end of a grant is in the audit chain even when nobody looks.
"""

from __future__ import annotations

import secrets
from typing import Annotated, Any, Literal
from uuid import UUID

from fastapi import APIRouter, Depends, Path, Query, Request
from fastapi.responses import JSONResponse
from pydantic import Field

from . import audit, events, feed, jobqueue
from .access import allows, permit
from .auth import KNOWN_ROLES
from .db import Principal
from .deps import fresh_sign_in
from .faults import _Closed, parse
from .problems import ApiError, not_found
from .sessions import read_json

router = APIRouter(tags=["access"])

ID_RE = r"^bg_[0-9a-f]{20}$"
PENDING_MINUTES = 60
Role = Literal["field_worker", "dispatcher", "supervisor", "admin", "auditor"]
State = Literal["pending", "active", "expired", "denied", "revoked", "lapsed"]
assert set(Role.__args__) == set(KNOWN_ROLES)   # type: ignore[attr-defined]

STATE_SQL = f"""CASE WHEN g.approved IS NULL AND g.requested_at + interval '{PENDING_MINUTES} minutes' <= now()
                       THEN 'lapsed'
                     WHEN g.approved IS NULL THEN 'pending'
                     WHEN NOT g.approved THEN 'denied'
                     WHEN g.revoked_at IS NOT NULL THEN 'revoked'
                     WHEN g.expires_at <= now() THEN 'expired'
                     ELSE 'active' END"""
SELECT = f"""SELECT g.*, {STATE_SQL} AS state, u.display_name AS requested_by_name
             FROM app.break_glass g LEFT JOIN app.app_user u ON u.id = g.requested_by"""
OPEN = f"({STATE_SQL}) IN ('pending', 'active')"


class RequestBody(_Closed):
    role: Role
    reason: Annotated[str, Field(min_length=10, max_length=2000)]
    minutes: Annotated[int, Field(ge=5, le=240)] = 60


class DecisionBody(_Closed):
    approve: bool
    note: Annotated[str | None, Field(max_length=2000)] = None


def new_id() -> str:
    return f"bg_{secrets.token_hex(10)}"


def refuse_break_glass(p: Principal) -> None:
    """Governance actions need the role itself, not a break-glass grant of it."""
    if p.break_glass is not None:
        raise ApiError(403, "break_glass_refused", "a break-glass grant can't do this; it needs the role itself")


def render(row: dict[str, Any]) -> dict[str, Any]:
    iso = lambda v: v.isoformat() if v else None  # noqa: E731
    uid = lambda v: str(v) if v else None  # noqa: E731
    return {"id": row["id"], "state": row["state"], "role": row["role"], "reason": row["reason"],
            "minutes": row["minutes"], "requested_by": uid(row["requested_by"]),
            "requested_by_name": row["requested_by_name"], "requested_at": iso(row["requested_at"]),
            "decided_by": uid(row["decided_by"]), "decided_at": iso(row["decided_at"]),
            "decision_note": row["decision_note"], "expires_at": iso(row["expires_at"]),
            "revoked_by": uid(row["revoked_by"]), "revoked_at": iso(row["revoked_at"])}


async def _one(conn, gid: str, lock: bool = False) -> dict[str, Any]:
    row = await (await conn.execute(f"{SELECT} WHERE g.id = %s" + (" FOR UPDATE OF g" if lock else ""),
                                    (gid,))).fetchone()
    if row is None:
        raise not_found("no such break-glass request")
    return row


@router.post("/break-glass", operation_id="requestBreakGlass")
async def request_grant(request: Request, p: Principal = Depends(permit("break_glass.request"))):
    body: RequestBody = parse(RequestBody, await read_json(request, 8 * 1024))
    if body.role in p.roles:
        raise ApiError(409, "has_role", f"you already have the {body.role} role")
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        await conn.execute("SELECT pg_advisory_xact_lock(hashtextextended(%s, 0))", (f"break-glass:{p.user_id}",))
        if await (await conn.execute(f"SELECT 1 FROM app.break_glass g WHERE requested_by = %s AND {OPEN}",
                                     (p.user_id,))).fetchone():
            raise ApiError(409, "break_glass_open", "you have an open break-glass request or grant; end it first")
        gid = new_id()
        await conn.execute(
            "INSERT INTO app.break_glass (org_id, id, requested_by, role, reason, minutes) "
            "VALUES (%s, %s, %s, %s, %s, %s)",
            (p.org_id, gid, p.user_id, body.role, body.reason.strip(), body.minutes))
        await audit.record(conn, p.org_id, str(p.user_id), "break_glass.requested", gid,
                           {"role": body.role, "minutes": body.minutes, "reason": body.reason.strip()},
                           request.state.request_id)
        row = await _one(conn, gid)
        # T7.35 B4: admins' consoles hear of it now, without polling (the event carries no detail).
        await events.emit(conn, p.org_id, "dashboard", "break_glass", high=True)
        await feed.break_glass(conn, p.org_id, row, "requested")   # T7.14
    return JSONResponse(render(row), status_code=201, headers={"Cache-Control": "no-store"})


@router.get("/break-glass", operation_id="listBreakGlass")
async def list_grants(request: Request, state: Annotated[State | None, Query()] = None,
                      p: Principal = Depends(permit("break_glass.request"))):
    """Admins and auditors see everyone's; anyone else their own."""
    everyone = allows(p.roles, "break_glass.read_all", request.state.access.work_functions)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            f"{SELECT} WHERE (%s OR g.requested_by = %s) AND (%s::text IS NULL OR {STATE_SQL} = %s) "
            "ORDER BY g.requested_at DESC, g.id LIMIT 500", (everyone, p.user_id, state, state))).fetchall()
    return {"grants": [render(r) for r in rows]}


@router.post("/break-glass/{grant_id}/decision", operation_id="decideBreakGlass")
async def decide(grant_id: Annotated[str, Path(pattern=ID_RE)], request: Request,
                 p: Principal = Depends(permit("break_glass.decide"))):
    refuse_break_glass(p)
    fresh_sign_in(request, p)
    body: DecisionBody = parse(DecisionBody, await read_json(request, 8 * 1024))
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await _one(conn, grant_id, lock=True)
        if row["requested_by"] == p.user_id:
            raise ApiError(403, "own_request", "a second person must decide your own request")
        if row["state"] != "pending":
            raise ApiError(409, "not_pending", f"this request is {row['state']}")
        await conn.execute(
            """UPDATE app.break_glass SET decided_by = %s, decided_at = now(), approved = %s, decision_note = %s,
                      expires_at = CASE WHEN %s THEN now() + make_interval(mins => minutes) END,
                      closed_noted = NOT %s
               WHERE id = %s""", (p.user_id, body.approve, body.note, body.approve, body.approve, grant_id))
        row = await _one(conn, grant_id)
        action = "break_glass.approved" if body.approve else "break_glass.denied"
        await audit.record(conn, p.org_id, str(p.user_id), action, grant_id,
                           {"requested_by": str(row["requested_by"]), "role": row["role"], "minutes": row["minutes"],
                            "expires_at": render(row)["expires_at"], "note": body.note},
                           request.state.request_id)
        await events.emit(conn, p.org_id, "dashboard", "break_glass")
        await feed.break_glass(conn, p.org_id, row, "approved" if body.approve else "denied")   # T7.14
    return JSONResponse(render(row), headers={"Cache-Control": "no-store"})


@router.post("/break-glass/{grant_id}/revocation", operation_id="revokeBreakGlass")
async def revoke(grant_id: Annotated[str, Path(pattern=ID_RE)], request: Request,
                 p: Principal = Depends(permit("break_glass.request"))):
    """The grantee, or an admin (not by a grant), ends a live grant early. A pending request just lapses."""
    admin = p.break_glass is None and allows(p.roles, "break_glass.decide", request.state.access.work_functions)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await _one(conn, grant_id, lock=True)
        if row["requested_by"] != p.user_id and not admin:
            raise not_found("no such break-glass request")
        if row["state"] != "active":
            raise ApiError(409, "not_active", f"this grant is {row['state']}")
        await conn.execute("UPDATE app.break_glass SET revoked_by = %s, revoked_at = now(), closed_noted = true "
                           "WHERE id = %s", (p.user_id, grant_id))
        action = "break_glass.revoked"
        await audit.record(conn, p.org_id, str(p.user_id), action, grant_id,
                           {"requested_by": str(row["requested_by"]), "role": row["role"]}, request.state.request_id)
        row = await _one(conn, grant_id)
        await events.emit(conn, p.org_id, "dashboard", "break_glass")
        await feed.break_glass(conn, p.org_id, row, "revoked")   # T7.14
    return JSONResponse(render(row), headers={"Cache-Control": "no-store"})


async def close_lapsed(conn, org_id: UUID | str) -> int:
    """Audit events for grants that ran out and requests nobody decided; each once. Returns how many."""
    rows = await (await conn.execute(
        f"""UPDATE app.break_glass g SET closed_noted = true
            WHERE NOT closed_noted AND {STATE_SQL} IN ('expired', 'lapsed')
            RETURNING id, requested_by, role, expires_at, {STATE_SQL} AS state""")).fetchall()
    for r in rows:
        await audit.record(conn, UUID(str(org_id)), "system", f"break_glass.{r['state']}", r["id"],
                           {"requested_by": str(r["requested_by"]), "role": r["role"],
                            "expires_at": r["expires_at"].isoformat() if r["expires_at"] else None})
    if rows:
        await events.emit(conn, org_id, "dashboard", "break_glass")
    for r in rows:
        await feed.break_glass(conn, org_id, r, r["state"])   # T7.14
    return len(rows)


@jobqueue.tasks.periodic(cron="*/5 * * * *", periodic_id="break_glass_close")
@jobqueue.tasks.task(name="break_glass_close_all", queue="maint")
async def break_glass_close_all(timestamp: int) -> None:
    from .anchoring import _fan_out

    await _fan_out("fv:break_glass_close", lambda o: {"org_id": o}, lambda o: f"break-glass:{o}:{timestamp}")


@jobqueue.tasks.task(name="break_glass_close", queue="maint")
async def break_glass_close(org_id: str) -> None:
    res = jobqueue.resources()
    async with res.db.tx(org_id) as conn:
        await close_lapsed(conn, org_id)
