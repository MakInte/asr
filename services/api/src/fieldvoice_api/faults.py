"""Faults (plan 14 T6.6, T6.12, T6.13, T6.37; 15 §3.5): `/hazard-flags`.

A fault (HazardFlag) is a red pin: a hazard code, a severity and a point. Any worker in the org files one
and every crew sees it. Its status moves through the state machine below, as far as the caller's role
allows; each move bumps `version` (ETag / If-Match, as for Reports) and appends a revision with who, when
and where. A confirmed hazard Report with a pin files its fault itself (`flag_from_report`).

Who may move a fault where is `access.PERMISSIONS` (provisional until 14 Q1 is answered). A user restricted
to territories sees only the faults inside them and their own (migration 0018).
"""

from __future__ import annotations

import hashlib
from typing import Annotated, Any, Literal

from fastapi import APIRouter, Depends, Path, Query, Request
from fastapi.responses import JSONResponse
from fieldvoice_core.review import GeoPoint
from pydantic import BaseModel, ConfigDict, Field, ValidationError

from . import access, audit, config, fastpath, feed
from .access import allows
from .auth import READ
from .db import Database, Principal
from .deps import db, require
from .digest import jcs
from .events import emit_both
from .problems import ApiError, not_found
from .report_store import etag
from .sessions import read_json, validation_errors

router = APIRouter(tags=["faults"])

Status = Literal["reported", "assigned", "in_progress", "remediated", "verified", "cancelled", "duplicate"]
FID_RE = r"^flt_[0-9a-f]{32}$"
Fid = Annotated[str, Path(pattern=FID_RE)]

OPEN = ("reported", "assigned", "in_progress")
SHOWN = (*OPEN, "remediated")  # the map's red and green pins
CLOSED = ("verified", "cancelled", "duplicate")
FT, MI = 0.3048, 1609.344  # metres; the radii are org settings (config.py: duplicate_distance_ft, nearby_radius_mi)
MAX_RADIUS_M = 80_000.0
LIST_LIMIT = 500

#: from → the statuses it may move to (15 §3.5). Forward steps up to `remediated` may be skipped: a crew
#: that finds a fault and fixes it on the spot goes straight there. `remediated → in_progress` reopens.
NEXT: dict[str, frozenset[str]] = {
    "reported": frozenset({"assigned", "in_progress", "remediated", "cancelled", "duplicate"}),
    "assigned": frozenset({"in_progress", "remediated", "cancelled", "duplicate"}),
    "in_progress": frozenset({"remediated", "cancelled", "duplicate"}),
    "remediated": frozenset({"verified", "in_progress", "cancelled", "duplicate"}),
    "verified": frozenset(),
    "cancelled": frozenset(),
    "duplicate": frozenset(),
}

def allowed(frm: str, to: str) -> bool:
    return to in NEXT[frm]


def may_move(roles: tuple[str, ...], frm: str, to: str, *, own: bool,
             work_functions: frozenset[str] = frozenset()) -> bool:
    """Whether a caller with [roles] may move a fault from [frm] to [to]; [own]: they filed it. The rules
    are `access.PERMISSIONS` (`fault.move.<to>`, `fault.reopen`, `fault.cancel_own_reported`)."""
    if frm == "remediated" and to == "in_progress":
        return allows(roles, "fault.reopen", work_functions)
    if to == "cancelled" and own and frm == "reported" and allows(roles, "fault.cancel_own_reported", work_functions):
        return True
    return allows(roles, f"fault.move.{to}", work_functions)


# ---- bodies ------------------------------------------------------------------------------------


class _Closed(BaseModel):
    model_config = ConfigDict(extra="forbid")


HazardType = Annotated[str, Field(pattern=r"^[a-z][a-z0-9_]{0,47}$")]
Severity = Literal["info", "low", "medium", "high", "critical"]


class CreateBody(_Closed):
    hazard_type: HazardType
    severity: Severity
    point: GeoPoint
    note: Annotated[str, Field(max_length=500)] | None = None
    confirm_new: bool = False


class TransitionBody(_Closed):
    to: Status
    point: GeoPoint | None = None
    duplicate_of: Annotated[str, Field(pattern=FID_RE)] | None = None
    note: Annotated[str, Field(max_length=500)] | None = None


def parse(model: type[BaseModel], raw: Any) -> Any:
    try:
        return model.model_validate(raw)
    except ValidationError as e:
        raise ApiError(422, "schema_invalid_fields", "body does not match the API", errors=validation_errors(e)) from e


def lonlat(p: GeoPoint) -> tuple[float, float]:
    lon, lat = p.coordinates
    return float(lon), float(lat)


# ---- rows --------------------------------------------------------------------------------------

COLUMNS = """id, version, hazard_type, severity, status, ST_X(geom::geometry) AS lon, ST_Y(geom::geometry) AS lat,
             note, report_id, duplicate_of, group_id, identified_by, resolved_by, verified_by, create_sha256,
             created_at, updated_at"""
POINT_SQL = "ST_SetSRID(ST_MakePoint(%s, %s), 4326)::geography"


def render(row: dict[str, Any], me: Any = None) -> dict[str, Any]:
    """The wire fault; with [me] (the caller's user id), whether the caller filed or fixed it."""
    out = {
        "id": row["id"], "version": row["version"], "hazard_type": row["hazard_type"], "severity": row["severity"],
        "status": row["status"], "point": {"type": "Point", "coordinates": [row["lon"], row["lat"]]},
        "note": row["note"], "report_id": row["report_id"], "duplicate_of": row["duplicate_of"],
        "group_id": row["group_id"],
        "identified_by": str(row["identified_by"]),
        "resolved_by": str(row["resolved_by"]) if row["resolved_by"] else None,
        "verified_by": str(row["verified_by"]) if row["verified_by"] else None,
        "created_at": row["created_at"].isoformat(), "updated_at": row["updated_at"].isoformat(),
    }
    if me is not None:
        out["identified_by_me"] = row["identified_by"] == me
        out["resolved_by_me"] = row["resolved_by"] == me
    if "distance_m" in row:
        out["distance_m"] = round(float(row["distance_m"]), 1)
    return out


def respond(row: dict[str, Any], me: Any, status: int = 200, replay: bool = False, **extra: Any) -> JSONResponse:
    headers = {"ETag": etag(row["version"])}
    if replay:
        headers["Idempotent-Replayed"] = "true"
    return JSONResponse({**render(row, me), **extra}, status_code=status, headers=headers)


def digest(kind: str, raw: Any) -> bytes:
    return hashlib.sha256(kind.encode() + b"\0" + jcs(raw)).digest()


async def load(conn, fid: str, lock: bool = False) -> dict[str, Any]:
    row = await (await conn.execute(f"SELECT {COLUMNS} FROM app.hazard_flag WHERE id = %s"
                                    + (" FOR UPDATE" if lock else ""), (fid,))).fetchone()
    if row is None:
        raise not_found("no such fault")
    return row


async def file_flag(conn, p: Principal, *, hazard_type: str, severity: str, lon: float, lat: float,
                    note: str | None, report_id: str | None, key: str | None, request_sha256: bytes,
                    request_id: str) -> dict[str, Any]:
    """Insert a `reported` fault and its first revision; audited. It joins a storm event (plan 4.7): the one
    the filer's current crew works, or else the org's only active real one (a drill's storm takes only its own
    crews' faults, plan 6.8); with none or several, none."""
    row = await (await conn.execute(
        f"""INSERT INTO app.hazard_flag (org_id, hazard_type, severity, geom, note, report_id, identified_by,
                                          create_key, create_sha256, storm_event_id)
            VALUES (%s, %s, %s, {POINT_SQL}, %s, %s, %s, %s, %s, coalesce(
              (SELECT c.storm_event_id FROM app.crew_member m JOIN app.crew c ON c.id = m.crew_id
               JOIN app.storm_event s ON s.id = c.storm_event_id
               WHERE m.user_id = %s AND m.left_at IS NULL AND s.status = 'active'),
              (SELECT min(id) FROM app.storm_event WHERE status = 'active' AND NOT exercise
               HAVING count(*) = 1))) RETURNING id""",
        (p.org_id, hazard_type, severity, lon, lat, note, report_id, p.user_id, key, request_sha256,
         p.user_id))).fetchone()
    await conn.execute(
        f"""INSERT INTO app.hazard_flag_revision (org_id, flag_id, version, from_status, to_status, actor, geom,
                                                   note, request_sha256)
            VALUES (%s, %s, 1, NULL, 'reported', %s, {POINT_SQL}, %s, %s)""",
        (p.org_id, row["id"], p.user_id, lon, lat, note, request_sha256))
    await audit.record(conn, p.org_id, str(p.user_id), "fault.reported", row["id"],
                       {"hazard_type": hazard_type, "report_id": report_id}, request_id)
    flag = await load(conn, row["id"])
    await feed.fault_filed(conn, p.org_id, row["id"])   # T7.14
    if report_id is not None:
        # T7.20: filed from a report without the duplicate check (a hazard must never wait); a nearby open
        # fault becomes a suggested duplicate link instead. A person filing by hand got the check already.
        from .links import suggest_duplicate

        await suggest_duplicate(conn, p.org_id, row["id"])
    from .linking import enqueue as find_links   # T7.22: duplicates and related faults, scored, after commit

    await find_links(conn, p.org_id, row["id"])
    from .recommend import enqueue as suggest   # T7.19: who could take it (recommend imports this module)

    await suggest(conn, p.org_id, row["id"], severity)
    await emit_both(conn, p.org_id, "hazard_flag")  # every map refetches (plan 0.4); last write
    return flag


# ---- routes ------------------------------------------------------------------------------------


@router.post("/hazard-flags", operation_id="createHazardFlag")
async def create_hazard_flag(request: Request, p: Principal = Depends(require(READ)), database: Database = Depends(db)):
    raw = await read_json(request, 16 * 1024)
    body: CreateBody = parse(CreateBody, raw)
    key = request.headers.get("Idempotency-Key")
    if key is not None and not 1 <= len(key) <= 64:
        raise ApiError(400, "invalid_request", "Idempotency-Key must be 1 to 64 characters")
    sha = digest("create", raw)
    lon, lat = lonlat(body.point)
    async with database.as_principal(p, request.state.request_id) as conn:
        if key is not None:
            prev = await (await conn.execute(
                f"SELECT {COLUMNS} FROM app.hazard_flag WHERE identified_by = %s AND create_key = %s",
                (p.user_id, key))).fetchone()
            if prev is not None:
                if bytes(prev["create_sha256"]) != sha:
                    raise ApiError(422, "idempotency_key_reused", "this Idempotency-Key was used with another body")
                return respond(prev, p.user_id, replay=True)
        if not body.confirm_new:
            dup_m = (await config.effective_for(conn, p)).settings["duplicate_distance_ft"] * FT
            near = await (await conn.execute(
                f"""SELECT {COLUMNS}, ST_Distance(geom, {POINT_SQL}) AS distance_m FROM app.hazard_flag
                    WHERE hazard_type = %s AND status = ANY(%s) AND ST_DWithin(geom, {POINT_SQL}, %s)
                    ORDER BY distance_m LIMIT 5""",
                (lon, lat, body.hazard_type, list(OPEN), lon, lat, dup_m))).fetchall()
            if near:
                raise ApiError(409, "possible_duplicate", f"an open fault of this type is within {dup_m / FT:g} ft",
                               extra={"existing": [render(r, p.user_id) for r in near]})
        row = await file_flag(conn, p, hazard_type=body.hazard_type, severity=body.severity, lon=lon, lat=lat,
                              note=body.note, report_id=None, key=key, request_sha256=sha,
                              request_id=request.state.request_id)
    return respond(row, p.user_id, status=201)


@router.get("/hazard-flags", operation_id="listHazardFlags")
async def list_hazard_flags(request: Request,
                            lat: Annotated[float, Query(ge=-90, le=90)],
                            lon: Annotated[float, Query(ge=-180, le=180)],
                            radius_m: Annotated[float | None, Query(gt=0, le=MAX_RADIUS_M)] = None,
                            include_closed: bool = False,
                            p: Principal = Depends(require(READ)), database: Database = Depends(db)):
    statuses = list(SHOWN + CLOSED) if include_closed else list(SHOWN)
    async with database.as_principal(p, request.state.request_id) as conn:
        if radius_m is None:
            radius_m = (await config.effective_for(conn, p)).settings["nearby_radius_mi"] * MI
        rows = await (await conn.execute(
            f"""SELECT {COLUMNS}, ST_Distance(geom, {POINT_SQL}) AS distance_m FROM app.hazard_flag
                WHERE status = ANY(%s) AND ST_DWithin(geom, {POINT_SQL}, %s)
                ORDER BY distance_m, id LIMIT %s""",
            (lon, lat, statuses, lon, lat, radius_m, LIST_LIMIT))).fetchall()
    return {"flags": [render(r, p.user_id) for r in rows]}


@router.get("/hazard-flags/{fid}", operation_id="getHazardFlag")
async def get_hazard_flag(fid: Fid, request: Request, p: Principal = Depends(require(READ)),
                          database: Database = Depends(db)):
    async with database.as_principal(p, request.state.request_id) as conn:
        row = await load(conn, fid)
        history = await (await conn.execute(
            """SELECT version, from_status, to_status, actor, created_at, note,
                      ST_X(geom::geometry) AS lon, ST_Y(geom::geometry) AS lat
               FROM app.hazard_flag_revision WHERE flag_id = %s ORDER BY version""", (fid,))).fetchall()
    return respond(row, p.user_id, history=[{
        "version": h["version"], "from": h["from_status"], "to": h["to_status"], "actor": str(h["actor"]),
        "at": h["created_at"].isoformat(), "note": h["note"],
        "point": None if h["lon"] is None else {"type": "Point", "coordinates": [h["lon"], h["lat"]]},
    } for h in history])


@router.post("/hazard-flags/{fid}/transitions", operation_id="transitionHazardFlag")
async def transition_hazard_flag(fid: Fid, request: Request, p: Principal = Depends(require(READ)),
                                 database: Database = Depends(db)):
    raw = await read_json(request, 16 * 1024)
    body: TransitionBody = parse(TransitionBody, raw)
    if_match = request.headers.get("If-Match")
    key = request.headers.get("Idempotency-Key")
    if key is not None and not 1 <= len(key) <= 64:
        raise ApiError(400, "invalid_request", "Idempotency-Key must be 1 to 64 characters")
    if (body.to == "duplicate") != (body.duplicate_of is not None):
        raise ApiError(422, "schema_invalid_fields", "duplicate_of is required with, and only with, to=duplicate",
                       errors=[{"pointer": "/duplicate_of", "message": "required with to=duplicate only"}])
    sha = digest("transition", raw)
    async with database.as_principal(p, request.state.request_id) as conn:
        row = await load(conn, fid, lock=True)
        if key is not None:
            prev = await (await conn.execute(
                "SELECT request_sha256 FROM app.hazard_flag_revision WHERE flag_id = %s AND idempotency_key = %s",
                (fid, key))).fetchone()
            if prev is not None:
                if bytes(prev["request_sha256"]) != sha:
                    raise ApiError(422, "idempotency_key_reused", "this Idempotency-Key was used with another body")
                return respond(row, p.user_id, replay=True)
        if if_match is None:
            raise ApiError(428, "precondition_required", 'If-Match: "<version>" is required')
        if etag(row["version"]) not in [t.strip().removeprefix("W/") for t in if_match.split(",")]:
            raise ApiError(412, "version_conflict", f"the fault is at version {row['version']}",
                           headers={"ETag": etag(row["version"])},
                           extra={"current_version": row["version"], "flag": render(row, p.user_id)})
        frm, to = row["status"], body.to
        if not allowed(frm, to):
            raise ApiError(409, "invalid_transition", f"a {frm} fault can't become {to}")
        mine = await access.load(conn, p)
        if not may_move(p.roles, frm, to, own=row["identified_by"] == p.user_id, work_functions=mine.work_functions):
            raise ApiError(403, "forbidden", f"your role can't move a fault to {to}")
        changes: dict[str, Any] = {}
        if to == "remediated":
            if (config.merge(await config.layers_for(conn, p.org_id)).settings["after_photo_required"]
                    and await (await conn.execute(
                        "SELECT 1 FROM app.photo WHERE flag_id = %s AND kind = 'after' AND layer = 'photo' LIMIT 1",
                        (fid,))).fetchone() is None):
                raise ApiError(409, "after_photo_required", "add an after photo of the fix first (APP-PHO-4)")
            changes["resolved_by"] = p.user_id
        if to == "in_progress" and frm == "remediated":
            changes["resolved_by"] = None  # reopened: whoever fixes it next is credited
        if to == "verified":
            if row["resolved_by"] == p.user_id:
                raise ApiError(409, "invalid_transition", "someone other than the resolver verifies a fault")
            if (config.merge(await config.layers_for(conn, p.org_id)).settings["reenergize_checklist_required"]
                    and await (await conn.execute(   # signoffs.reenergize_signed, inline: signoffs imports faults
                        """SELECT 1 FROM app.sign_off s WHERE s.kind = 'safe_to_reenergize' AND (s.flag_id = %s
                             OR s.work_order_id IN (SELECT work_order_id FROM app.work_order_flag WHERE flag_id = %s))
                           LIMIT 1""", (fid, fid))).fetchone() is None):
                raise ApiError(409, "checklist_required",
                               "sign the Safe to Re-Energize checklist for this fault first (plan 3.5)")
            changes["verified_by"] = p.user_id
        lon, lat = lonlat(body.point) if body.point else (None, None)
        if to == "duplicate":
            # T7.21: marking a duplicate is confirming a duplicate link; the fault joins the other's group, and
            # `duplicate_of` is that group's primary.
            from . import links   # links imports this module

            await links.mark_duplicate(conn, p, row, body.duplicate_of, note=body.note, point=(lon, lat), key=key,
                                       sha=sha, request_id=request.state.request_id)
        else:
            await apply_move(conn, p, row, to, changes, note=body.note, point=(lon, lat), key=key, sha=sha,
                             request_id=request.state.request_id)
        new = await load(conn, fid)
        await emit_both(conn, p.org_id, "hazard_flag")
    return respond(new, p.user_id)


async def apply_move(conn, p: Principal, row: dict[str, Any], to: str, changes: dict[str, Any], *,
                     note: str | None = None, point: tuple[float | None, float | None] = (None, None),
                     key: str | None = None, sha: bytes, request_id: str, action: str | None = None,
                     what: str | None = None) -> None:
    """Apply a checked move of fault [row] to status [to] with the column [changes]: the next version, its
    revision, the audit event (`fault.<to>` unless [action]) and the feed item. The caller emits the event."""
    fid, frm = row["id"], row["status"]
    changes = {"status": to, **changes}
    sets = ", ".join(f"{k} = %s" for k in changes)
    await conn.execute(f"UPDATE app.hazard_flag SET {sets}, version = version + 1, updated_at = now() WHERE id = %s",
                       (*changes.values(), fid))
    lon, lat = point
    await conn.execute(
        """INSERT INTO app.hazard_flag_revision (org_id, flag_id, version, from_status, to_status, actor, geom,
                                                  note, idempotency_key, request_sha256)
           VALUES (%s, %s, %s, %s, %s, %s,
                   CASE WHEN %s::float8 IS NULL THEN NULL ELSE ST_SetSRID(ST_MakePoint(%s, %s), 4326)::geography END,
                   %s, %s, %s)""",
        (p.org_id, fid, row["version"] + 1, frm, to, p.user_id, lon, lon, lat, note, key, sha))
    detail = {"from": frm, "version": row["version"] + 1}
    if changes.get("duplicate_of"):
        detail["duplicate_of"] = changes["duplicate_of"]
    await audit.record(conn, p.org_id, str(p.user_id), action or f"fault.{to}", fid, detail, request_id)
    await feed.fault_changed(conn, p.org_id, fid, p.user_id, what or f"moved to {to.replace('_', ' ')}",
                             from_status=frm)   # T7.14


# ---- from a confirmed hazard Report ------------------------------------------------------------


def hazard_code(report: dict[str, Any]) -> str:
    """The fault's hazard code from a hazard Report's `fields.hazard`, cut to the code's pattern."""
    raw = str((report.get("fields") or {}).get("hazard") or "hazard").lower()
    code = "".join(c if c.isalnum() else "_" for c in raw).strip("_")[:48]
    return code if code[:1].isalpha() else "hazard"


async def flag_from_report(conn, p: Principal, row: dict[str, Any], request_id: str) -> str | None:
    """A confirmed `utility.hazard` Report with a pin files its fault (14 T6.6), once per Report. A fault the
    fast path filed for it first gets the confirmed hazard type, severity and pin (fastpath.classify)."""
    report = row["body"]
    point = ((report.get("location") or {}).get("point") or {}).get("coordinates")
    if not str(row["report_type"]).startswith("utility.hazard") or not point:
        return None
    lon, lat = float(point[0]), float(point[1])
    # The urgent fast path (or the pipeline) may have filed it already: classified and moved to the pin, not twice.
    existing = await fastpath.classify(conn, {"org_id": p.org_id, "user_id": p.user_id}, row["id"],
                                       hazard_code(report), row["severity"], point=(lon, lat), actor=str(p.user_id))
    if existing is not None:
        return None
    flag = await file_flag(conn, p, hazard_type=hazard_code(report), severity=row["severity"],
                           lon=lon, lat=lat, note=report.get("title"),
                           report_id=row["id"], key=None, request_sha256=digest("report", row["id"]),
                           request_id=request_id)
    return flag["id"]
