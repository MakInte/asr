"""Mutual-aid onboarding and the day's briefing (plan 3.7).

Codes: a supervisor makes a time-limited enrolment code for one storm event and one territory
(`POST /mutual-aid/codes`), with the work functions, optional crew, account length and number of uses it
grants. The code is shown once; only its hash is kept.

Enrolment: a visiting lineworker, with no account yet, redeems the code (`POST /mutual-aid/enrolments`,
no token). The api makes a Keycloak-local "storm guest" account (guests.py) with a one-time password,
the app user, and a guest access row: the code's work functions, its one territory, and an end no later
than the org's `guest_access_hours`. RLS then shows the guest only faults and reports in that territory
(and their own), and every request after the end is refused (deps.resolve). The hourly `guest_expiry`
job turns ended accounts off in Keycloak. A supervisor can end a guest early.

Briefing: `GET /briefing` returns, around the day's work (the open work orders of the caller's crew, and
`lat`/`lon` if given): open faults, critical loads and active crew alerts, nearest first, each inside
the caller's territories. Restricted critical loads (residential critical care, D12) stay hidden from
everyone but supervisors, admins and auditors by their RLS policy.
"""

from __future__ import annotations

import hashlib
import logging
import secrets
from datetime import UTC, datetime, timedelta
from typing import Annotated
from uuid import UUID

from fastapi import APIRouter, Depends, Path, Query, Request
from fastapi.responses import JSONResponse
from pydantic import Field

from . import audit, jobqueue
from .access import permit
from .db import Principal
from .faults import OPEN, _Closed, parse
from .guests import GuestsUnavailable
from .nearby import MILE_M, tenant_setting
from .problems import ApiError, not_found, unavailable
from .sessions import read_json

log = logging.getLogger(__name__)
router = APIRouter(tags=["mutual-aid"])

ENR = r"^enr_[0-9a-f]{32}$"
CodeId = Annotated[str, Path(pattern=ENR)]
CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
CODE_LEN = 12   # 60 bits, shown as XXXX-XXXX-XXXX
REDEEM_ERRORS = {
    "unknown": (404, "code_unknown", "no such enrolment code"),
    "expired": (410, "code_expired", "this enrolment code has expired; ask the supervisor for a new one"),
    "revoked": (410, "code_revoked", "this enrolment code was withdrawn"),
    "used_up": (410, "code_used_up", "this enrolment code has been used as often as it may be"),
    "storm_closed": (410, "storm_closed", "the storm this code was for is closed"),
}


def new_code() -> str:
    raw = "".join(secrets.choice(CROCKFORD) for _ in range(CODE_LEN))
    return "-".join(raw[i:i + 4] for i in range(0, CODE_LEN, 4))


def code_hash(code: str) -> bytes:
    """Read as typed: case, spaces and dashes don't matter, and O, I, L read as 0, 1, 1 (Crockford)."""
    norm = "".join(c for c in code.upper() if c.isalnum()).translate(str.maketrans("OIL", "011"))
    return hashlib.sha256(norm.encode()).digest()


# ---- codes ---------------------------------------------------------------------------------------


class CodeBody(_Closed):
    storm_event_id: Annotated[str, Field(pattern=r"^stm_[0-9a-f]{32}$")]
    territory_id: Annotated[str, Field(pattern=r"^ter_[0-9a-f]{32}$")]
    work_functions: Annotated[list[Annotated[str, Field(pattern=r"^[a-z][a-z0-9_]{0,47}$")]], Field(max_length=20)] = []
    crew_id: Annotated[str, Field(pattern=r"^crw_[0-9a-f]{32}$")] | None = None
    guest_hours: Annotated[int, Field(ge=1, le=720)] | None = None
    valid_hours: Annotated[int, Field(ge=1, le=168)] = 24
    max_uses: Annotated[int, Field(ge=1, le=500)] = 20
    note: Annotated[str, Field(max_length=200)] | None = None


CODE_COLS = """id, storm_event_id, territory_id, work_functions, crew_id, guest_hours, max_uses, uses, expires_at,
               revoked_at, note, created_by, created_at"""


def code_view(r) -> dict:
    now = datetime.now(UTC)
    status = ("revoked" if r["revoked_at"] else "expired" if r["expires_at"] <= now
              else "used_up" if r["uses"] >= r["max_uses"] else "active")
    return {"id": r["id"], "storm_event_id": r["storm_event_id"], "territory_id": r["territory_id"],
            "work_functions": list(r["work_functions"]), "crew_id": r["crew_id"], "guest_hours": r["guest_hours"],
            "max_uses": r["max_uses"], "uses": r["uses"], "expires_at": r["expires_at"].isoformat(),
            "revoked_at": r["revoked_at"].isoformat() if r["revoked_at"] else None, "status": status,
            "note": r["note"], "created_by": str(r["created_by"]), "created_at": r["created_at"].isoformat()}


@router.post("/mutual-aid/codes", operation_id="createEnrolmentCode")
async def create_code(request: Request, p: Principal = Depends(permit("guest.manage"))):
    body: CodeBody = parse(CodeBody, await read_json(request, 8192))
    code = new_code()
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        storm = await (await conn.execute("SELECT status FROM app.storm_event WHERE id = %s",
                                          (body.storm_event_id,))).fetchone()
        if storm is None or storm["status"] != "active":
            raise ApiError(422, "unknown_storm_event", "no such active storm event")
        if await (await conn.execute("SELECT 1 FROM app.territory WHERE id = %s",
                                     (body.territory_id,))).fetchone() is None:
            raise ApiError(422, "unknown_territory", "no such territory")
        codes = sorted(set(body.work_functions))
        known = {r["code"] for r in await (await conn.execute(
            "SELECT code FROM app.work_function WHERE code = ANY(%s::text[])", (codes,))).fetchall()}
        if set(codes) - known:
            raise ApiError(422, "unknown_work_function", f"no such work function: {', '.join(sorted(set(codes) - known))}")
        if body.crew_id and await (await conn.execute("SELECT 1 FROM app.crew WHERE id = %s AND active",
                                                      (body.crew_id,))).fetchone() is None:
            raise ApiError(422, "unknown_crew", "no such active crew")
        cap = int(await tenant_setting(conn, p.org_id, "guest_access_hours"))
        hours = min(body.guest_hours or cap, cap)
        row = await (await conn.execute(
            f"""INSERT INTO app.enrolment_code (org_id, code_sha256, storm_event_id, territory_id, work_functions,
                                                crew_id, guest_hours, max_uses, expires_at, note, created_by)
                VALUES (%s, %s, %s, %s, %s, %s, %s, %s, now() + %s, %s, %s) RETURNING {CODE_COLS}""",
            (p.org_id, code_hash(code), body.storm_event_id, body.territory_id, codes, body.crew_id, hours,
             body.max_uses, timedelta(hours=body.valid_hours), body.note, p.user_id))).fetchone()
        await audit.record(conn, p.org_id, str(p.user_id), "guest.code_created", row["id"],
                           {"storm_event_id": body.storm_event_id, "territory_id": body.territory_id,
                            "max_uses": body.max_uses, "guest_hours": hours}, request.state.request_id)
    return JSONResponse({**code_view(row), "code": code}, status_code=201, headers={"Cache-Control": "no-store"})


@router.get("/mutual-aid/codes", operation_id="listEnrolmentCodes")
async def list_codes(request: Request, p: Principal = Depends(permit("guest.manage")),
                     storm_event_id: Annotated[str | None, Query(pattern=r"^stm_[0-9a-f]{32}$")] = None):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            f"SELECT {CODE_COLS} FROM app.enrolment_code WHERE %s::text IS NULL OR storm_event_id = %s "
            "ORDER BY created_at DESC LIMIT 500", (storm_event_id, storm_event_id))).fetchall()
    return {"codes": [code_view(r) for r in rows]}


@router.post("/mutual-aid/codes/{code_id}/revocation", operation_id="revokeEnrolmentCode")
async def revoke_code(code_id: CodeId, request: Request, p: Principal = Depends(permit("guest.manage"))):
    """No more enrolments with it; guests already made keep their accounts until they end."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(
            f"UPDATE app.enrolment_code SET revoked_at = coalesce(revoked_at, now()) WHERE id = %s RETURNING {CODE_COLS}",
            (code_id,))).fetchone()
        if row is None:
            raise not_found("no such enrolment code")
        await audit.record(conn, p.org_id, str(p.user_id), "guest.code_revoked", code_id, None, request.state.request_id)
    return code_view(row)


# ---- enrolment (no token) ------------------------------------------------------------------------


class EnrolBody(_Closed):
    code: Annotated[str, Field(min_length=12, max_length=40)]
    display_name: Annotated[str, Field(min_length=1, max_length=100)]
    company: Annotated[str, Field(min_length=1, max_length=200)]
    email: Annotated[str, Field(max_length=200, pattern=r"^[^@\s]+@[^@\s]+$")] | None = None


@router.post("/mutual-aid/enrolments", operation_id="enrolGuest")
async def enrol_guest(request: Request):
    """Redeem a code for a storm guest account. The password is shown once and must be changed at first
    sign-in."""
    body: EnrolBody = parse(EnrolBody, await read_json(request, 4096))
    guests = request.app.state.guests
    if guests is None:
        raise unavailable("guest accounts are not configured (FV_KC_ADMIN_URL)")
    username = "guest-" + "".join(secrets.choice("abcdefghjkmnpqrstuvwxyz23456789") for _ in range(8))
    password = secrets.token_urlsafe(12)
    kc_id = None
    try:
        async with request.app.state.db.tx(request_id=request.state.request_id) as conn:
            got = await (await conn.execute("SELECT * FROM app.redeem_enrolment_code(%s)",
                                            (code_hash(body.code),))).fetchone()
            if got["status"] != "ok":
                raise ApiError(*REDEEM_ERRORS[got["status"]])
            org_id = got["org_id"]
            await conn.execute("SELECT set_config('app.org_id', %s, true)", (str(org_id),))
            org = await (await conn.execute("SELECT slug, kc_org_id FROM app.org WHERE id = %s", (org_id,))).fetchone()
            hours = min(got["guest_hours"], int(await tenant_setting(conn, org_id, "guest_access_hours")))
            ends = (await (await conn.execute("SELECT now() + %s AS t", (timedelta(hours=hours),))).fetchone())["t"]
            try:
                kc_id = await guests.create(kc_org_id=org["kc_org_id"], org_alias=org["slug"], username=username,
                                            display_name=body.display_name, email=body.email, password=password,
                                            expires_at=ends)
            except GuestsUnavailable as e:
                raise unavailable(f"couldn't make the account: {e}") from e
            user = await (await conn.execute(
                "INSERT INTO app.app_user (org_id, kc_sub, display_name, roles) VALUES (%s, %s, %s, %s) RETURNING id",
                (org_id, kc_id, body.display_name, ["field_worker"]))).fetchone()
            await conn.execute(
                """INSERT INTO app.user_access (org_id, user_id, work_functions, territory_ids, expires_at)
                   VALUES (%s, %s, %s, %s, %s)""",
                (org_id, user["id"], list(got["work_functions"]), [got["territory_id"]], ends))
            if got["crew_id"]:
                await conn.execute("INSERT INTO app.crew_member (org_id, crew_id, user_id) VALUES (%s, %s, %s)",
                                   (org_id, got["crew_id"], user["id"]))
            await conn.execute(
                """INSERT INTO app.guest_account (org_id, user_id, code_id, kc_user_id, username, company, expires_at)
                   VALUES (%s, %s, %s, %s, %s, %s, %s)""",
                (org_id, user["id"], got["code_id"], kc_id, username, body.company, ends))
            await audit.record(conn, org_id, "guest", "guest.enrolled", str(user["id"]),
                               {"code_id": got["code_id"], "company": body.company, "ends": ends.isoformat()},
                               request.state.request_id)
    except Exception:
        if kc_id is not None:   # the account exists in Keycloak but not here: turn it off
            try:
                await guests.disable(kc_id)
            except GuestsUnavailable:
                log.warning("guest account %s was made in Keycloak but not stored; disable it by hand", kc_id)
        raise
    return JSONResponse({"username": username, "password": password, "org": org["slug"], "user_id": str(user["id"]),
                         "expires_at": ends.isoformat(), "storm_event_id": got["storm_event_id"],
                         "territory_id": got["territory_id"], "work_functions": list(got["work_functions"]),
                         "crew_id": got["crew_id"], "password_change_required": True},
                        status_code=201, headers={"Cache-Control": "no-store"})


# ---- guests --------------------------------------------------------------------------------------


GUEST_COLS = """g.user_id, g.code_id, g.username, g.company, g.expires_at, g.disabled_at, g.created_at, u.display_name,
                c.storm_event_id, c.territory_id"""


def guest_view(r) -> dict:
    return {"user_id": str(r["user_id"]), "username": r["username"], "display_name": r["display_name"],
            "company": r["company"], "code_id": r["code_id"], "storm_event_id": r["storm_event_id"],
            "territory_id": r["territory_id"], "expires_at": r["expires_at"].isoformat(),
            "active": r["disabled_at"] is None and r["expires_at"] > datetime.now(UTC),
            "disabled_at": r["disabled_at"].isoformat() if r["disabled_at"] else None,
            "created_at": r["created_at"].isoformat()}


@router.get("/mutual-aid/guests", operation_id="listGuests")
async def list_guests(request: Request, p: Principal = Depends(permit("guest.manage"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            f"""SELECT {GUEST_COLS} FROM app.guest_account g JOIN app.app_user u ON u.id = g.user_id
                JOIN app.enrolment_code c ON c.id = g.code_id ORDER BY g.created_at DESC LIMIT 1000""")).fetchall()
    return {"guests": [guest_view(r) for r in rows]}


async def end_guest(conn, org_id, user_id: UUID, guests, actor: str, request_id: str = "") -> None:
    await conn.execute("UPDATE app.user_access SET expires_at = least(expires_at, now()), updated_at = now() "
                       "WHERE user_id = %s", (user_id,))
    row = await (await conn.execute(
        "UPDATE app.guest_account SET expires_at = least(expires_at, now()) WHERE user_id = %s "
        "RETURNING kc_user_id, disabled_at", (user_id,))).fetchone()
    await conn.execute("UPDATE app.crew_member SET left_at = now() WHERE user_id = %s AND left_at IS NULL", (user_id,))
    if row["disabled_at"] is None and guests is not None:
        await guests.disable(row["kc_user_id"])
        await conn.execute("UPDATE app.guest_account SET disabled_at = now() WHERE user_id = %s", (user_id,))
    await audit.record(conn, org_id, actor, "guest.ended", str(user_id), None, request_id)


@router.post("/mutual-aid/guests/{user_id}/end", operation_id="endGuest")
async def end_guest_now(user_id: UUID, request: Request, p: Principal = Depends(permit("guest.manage"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        if await (await conn.execute("SELECT 1 FROM app.guest_account WHERE user_id = %s",
                                     (user_id,))).fetchone() is None:
            raise not_found("no such guest")
        try:
            await end_guest(conn, p.org_id, user_id, request.app.state.guests, str(p.user_id), request.state.request_id)
        except GuestsUnavailable as e:
            raise unavailable(f"couldn't turn the account off in Keycloak: {e}") from e
        row = await (await conn.execute(
            f"""SELECT {GUEST_COLS} FROM app.guest_account g JOIN app.app_user u ON u.id = g.user_id
                JOIN app.enrolment_code c ON c.id = g.code_id WHERE g.user_id = %s""", (user_id,))).fetchone()
    return guest_view(row)


async def disable_ended(conn, org_id, guests) -> int:
    """Turns off, in Keycloak, every guest account of the org that has ended; how many."""
    rows = await (await conn.execute(
        "SELECT user_id, kc_user_id FROM app.guest_account WHERE disabled_at IS NULL AND expires_at <= now()")).fetchall()
    for r in rows:
        try:
            await guests.disable(r["kc_user_id"])
        except GuestsUnavailable:
            log.warning("couldn't disable guest %s yet; the next run tries again", r["user_id"])
            continue
        await conn.execute("UPDATE app.guest_account SET disabled_at = now() WHERE user_id = %s", (r["user_id"],))
        await audit.record(conn, org_id, "system:guest_expiry", "guest.disabled", str(r["user_id"]), None)
    return len(rows)


@jobqueue.tasks.periodic(cron="7 * * * *", periodic_id="guest_expiry")
@jobqueue.tasks.task(name="guest_expiry", queue="maint")
async def guest_expiry(timestamp: int) -> None:
    from .guests import from_settings

    res = jobqueue.resources()
    guests = from_settings(res.settings) if res.settings else None
    if guests is None:
        return
    async with res.db.tx() as conn:
        orgs = [o["id"] for o in await (await conn.execute("SELECT id FROM app.org_ids()")).fetchall()]
    for org in orgs:
        async with res.db.tx(org_id=org) as conn:
            await disable_ended(conn, org, guests)


# ---- briefing ------------------------------------------------------------------------------------


@router.get("/briefing", operation_id="getBriefing")
async def briefing(request: Request, p: Principal = Depends(permit("briefing.read")),
                   lat: Annotated[float | None, Query(ge=-90, le=90)] = None,
                   lon: Annotated[float | None, Query(ge=-180, le=180)] = None,
                   radius_m: Annotated[float | None, Query(gt=0, le=50_000)] = None):
    if (lat is None) != (lon is None):
        raise ApiError(422, "invalid_request", "give both lat and lon, or neither")
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        radius = radius_m or float(await tenant_setting(conn, p.org_id, "nearby_radius_mi")) * MILE_M
        work = await (await conn.execute(
            """SELECT w.id, w.status, w.priority, w.etr, f.id AS flag_id,
                      ST_X(f.geom::geometry) AS lon, ST_Y(f.geom::geometry) AS lat
               FROM app.crew_member m JOIN app.work_order w ON w.crew_id = m.crew_id
               JOIN app.work_order_flag x ON x.work_order_id = w.id JOIN app.hazard_flag f ON f.id = x.flag_id
               WHERE m.user_id = %s AND m.left_at IS NULL AND w.status IN ('assigned', 'in_progress')
               ORDER BY w.priority, w.created_at""", (p.user_id,))).fetchall()
        points = [(r["lon"], r["lat"]) for r in work] + ([(lon, lat)] if lat is not None else [])
        if not points:
            raise ApiError(422, "no_work_area", "you have no open work orders: give lat and lon")
        area = "SRID=4326;MULTIPOINT(" + ",".join(f"({x} {y})" for x, y in points) + ")"
        near = {"area": area, "r": radius}
        hazards = await (await conn.execute(
            """SELECT id, hazard_type, severity, status, ST_X(geom::geometry) AS lon, ST_Y(geom::geometry) AS lat,
                      ST_Distance(geom, %(area)s::geography) AS d
               FROM app.hazard_flag WHERE status = ANY(%(open)s) AND ST_DWithin(geom, %(area)s::geography, %(r)s)
               ORDER BY array_position(ARRAY['critical', 'high', 'medium', 'low'], severity), d LIMIT 200""",
            {**near, "open": list(OPEN)})).fetchall()
        loads = await (await conn.execute(
            """SELECT id, category, name, ST_X(geom::geometry) AS lon, ST_Y(geom::geometry) AS lat,
                      ST_Distance(geom, %(area)s::geography) AS d
               FROM app.critical_load WHERE ST_DWithin(geom, %(area)s::geography, %(r)s) AND app.in_my_territory(geom)
               ORDER BY d LIMIT 200""", near)).fetchall()
        alerts = await (await conn.execute(
            """SELECT id, alert_type, expires_at, ST_X(geom::geometry) AS lon, ST_Y(geom::geometry) AS lat,
                      ST_Distance(geom, %(area)s::geography) AS d
               FROM app.crew_alert WHERE cleared_at IS NULL AND expires_at > now()
                 AND ST_DWithin(geom, %(area)s::geography, %(r)s) AND app.in_my_territory(geom)
               ORDER BY d LIMIT 200""", near)).fetchall()
        storms = await (await conn.execute(
            "SELECT id, name, exercise FROM app.storm_event WHERE status = 'active' ORDER BY started_at DESC")).fetchall()
        mine = request.state.access
        terr = []
        if mine.territory_ids is not None:
            terr = await (await conn.execute("SELECT id, name FROM app.territory WHERE id = ANY(%s::text[])",
                                             (list(mine.territory_ids),))).fetchall()
    pt = lambda r: {"type": "Point", "coordinates": [r["lon"], r["lat"]]}  # noqa: E731
    orders: dict[str, dict] = {}
    for r in work:
        o = orders.setdefault(r["id"], {"id": r["id"], "status": r["status"], "priority": r["priority"],
                                        "etr": r["etr"].isoformat() if r["etr"] else None, "flag_ids": []})
        o["flag_ids"].append(r["flag_id"])
    return {
        "generated_at": datetime.now(UTC).isoformat(), "radius_m": radius,
        "storm_events": [{"id": s["id"], "name": s["name"], "exercise": s["exercise"]} for s in storms],
        "territories": None if mine.territory_ids is None else [{"id": t["id"], "name": t["name"]} for t in terr],
        "access_ends_at": mine.expires_at.isoformat() if mine.expires_at else None,
        "work_orders": list(orders.values()),
        "hazards": [{"id": h["id"], "hazard_type": h["hazard_type"], "severity": h["severity"], "status": h["status"],
                     "point": pt(h), "distance_m": round(h["d"], 1)} for h in hazards],
        "critical_loads": [{"id": c["id"], "category": c["category"], "name": c["name"], "point": pt(c),
                            "distance_m": round(c["d"], 1)} for c in loads],
        "crew_alerts": [{"id": a["id"], "alert_type": a["alert_type"], "expires_at": a["expires_at"].isoformat(),
                         "point": pt(a), "distance_m": round(a["d"], 1)} for a in alerts],
    }
