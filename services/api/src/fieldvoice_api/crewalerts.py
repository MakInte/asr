"""Crew alerts (plan 3.1, APP-ALR-1..3, T6.15): a roadblock or flooding one crew reports for the others.

* `POST /crew-alerts`: any operator. Devices whose latest fix is within the org's `alert_radius_mi`
  (config, plan 0.6) get a `crew_alert` event on their stream (high: look now); dashboards get one too.
  It expires after `roadblock_expiry_h` / `flooding_expiry_h`. Idempotent with `Idempotency-Key`.
* `GET /crew-alerts` (active ones near a point, or all), `GET /crew-alerts/{aid}`.
* `POST /crew-alerts/{aid}/clearance`: any operator clears it ("road's open"); the clearer is credited
  (`cleared_by`, and `GET /crew-alerts/credits` counts reports and clearances per person).

Events carry no content (12 R10): phones fetch the list.
"""

from __future__ import annotations

from datetime import timedelta
from typing import Annotated, Any, Literal

from fastapi import APIRouter, Depends, Header, Path, Query, Request
from fastapi.responses import JSONResponse
from fieldvoice_core.review import GeoPoint
from pydantic import Field

from . import audit, nearby
from .access import permit
from .db import Principal
from .events import emit
from .faults import POINT_SQL, _Closed, digest, lonlat, parse
from .problems import ApiError, not_found
from .report_store import etag
from .sessions import read_json

router = APIRouter(tags=["field"])

AID_RE = r"^alr_[0-9a-f]{32}$"
Aid = Annotated[str, Path(pattern=AID_RE)]
COLUMNS = """id, version, alert_type, ST_X(geom::geometry) AS lon, ST_Y(geom::geometry) AS lat, note, storm_event_id,
             created_by, created_at, expires_at, cleared_by, cleared_at, create_key"""


class CreateBody(_Closed):
    alert_type: Literal["roadblock", "flooding"]
    point: GeoPoint
    note: Annotated[str, Field(max_length=500)] | None = None
    storm_event_id: Annotated[str, Field(pattern=r"^stm_[0-9a-f]{32}$")] | None = None


class ClearBody(_Closed):
    note: Annotated[str, Field(max_length=500)] | None = None


def render(row: dict[str, Any], now) -> dict[str, Any]:
    status = "cleared" if row["cleared_at"] else ("expired" if row["expires_at"] <= now else "active")
    out = {"id": row["id"], "version": row["version"], "alert_type": row["alert_type"], "status": status,
           "point": {"type": "Point", "coordinates": [row["lon"], row["lat"]]}, "note": row["note"],
           "storm_event_id": row["storm_event_id"], "created_by": str(row["created_by"]),
           "created_at": row["created_at"].isoformat(), "expires_at": row["expires_at"].isoformat(),
           "cleared_by": str(row["cleared_by"]) if row["cleared_by"] else None,
           "cleared_at": row["cleared_at"].isoformat() if row["cleared_at"] else None}
    if "distance_m" in row:
        out["distance_m"] = round(float(row["distance_m"]), 1)
    return out


async def _now(conn):
    return (await (await conn.execute("SELECT now() AS t")).fetchone())["t"]


async def notify_near(conn, org_id, lon: float, lat: float, type_: str, exclude_device=None) -> int:
    """`type_` to every device near the point, and to dashboards. Returns how many devices were told."""
    devices = await nearby.devices_near(conn, org_id, lon, lat, await nearby.alert_radius_m(conn, org_id))
    told = 0
    for d in devices:
        if d["device_id"] != exclude_device:
            await emit(conn, org_id, "device", type_, user_id=d["user_id"], device_id=d["device_id"], high=True)
            told += 1
    await emit(conn, org_id, "dashboard", type_)
    return told


@router.post("/crew-alerts", operation_id="createCrewAlert")
async def create_alert(request: Request, p: Principal = Depends(permit("crew_alert.create")),
                       idempotency_key: Annotated[str | None, Header(min_length=1, max_length=64)] = None):
    raw = await read_json(request, 8 * 1024)
    body: CreateBody = parse(CreateBody, raw)
    lon, lat = lonlat(body.point)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        now = await _now(conn)
        if idempotency_key is not None:
            prev = await (await conn.execute(
                f"SELECT {COLUMNS} FROM app.crew_alert WHERE created_by = %s AND create_key = %s",
                (p.user_id, idempotency_key))).fetchone()
            if prev is not None:
                return JSONResponse(render(prev, now), headers={"ETag": etag(prev["version"]),
                                                                "Idempotent-Replayed": "true"})
        hours = await nearby.tenant_setting(conn, p.org_id, f"{body.alert_type}_expiry_h")
        row = await (await conn.execute(
            f"""INSERT INTO app.crew_alert (org_id, alert_type, geom, note, storm_event_id, created_by, expires_at,
                                            create_key)
                VALUES (%s, %s, {POINT_SQL}, %s, %s, %s, now() + %s, %s) RETURNING {COLUMNS}""",
            (p.org_id, body.alert_type, lon, lat, body.note, body.storm_event_id, p.user_id,
             timedelta(hours=float(hours)), idempotency_key))).fetchone()
        await audit.record(conn, p.org_id, str(p.user_id), "crew_alert.created", row["id"],
                           {"alert_type": body.alert_type, "sha256": digest("crew_alert", raw).hex()},
                           request.state.request_id)
        told = await notify_near(conn, p.org_id, lon, lat, "crew_alert")
    return JSONResponse({**render(row, now), "notified": told}, status_code=201, headers={"ETag": etag(row["version"])})


@router.get("/crew-alerts", operation_id="listCrewAlerts")
async def list_alerts(request: Request, p: Principal = Depends(permit("crew_alert.read")),
                      lat: Annotated[float | None, Query(ge=-90, le=90)] = None,
                      lon: Annotated[float | None, Query(ge=-180, le=180)] = None,
                      radius_m: Annotated[float | None, Query(gt=0, le=200_000)] = None,
                      include_inactive: bool = False,
                      storm_event_id: Annotated[str | None, Query(pattern=r"^stm_[0-9a-f]{32}$")] = None,
                      alert_type: Literal["roadblock", "flooding"] | None = None):
    """Active alerts (not cleared, not expired), nearest first around (lon, lat) within `radius_m` (the
    org's alert radius by default), or newest first with no point. `include_inactive` adds the rest;
    `alert_type` keeps one kind (the map's roadblock and flooding layers, plan 4.6)."""
    if (lat is None) != (lon is None):
        raise ApiError(422, "invalid_request", "give both lat and lon, or neither")
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        now = await _now(conn)
        where, args = ["(%s OR (cleared_at IS NULL AND expires_at > now()))"], [include_inactive]
        if storm_event_id:
            where.append("storm_event_id = %s")
            args.append(storm_event_id)
        if alert_type:
            where.append("alert_type = %s")
            args.append(alert_type)
        if lon is not None:
            radius_m = radius_m or await nearby.alert_radius_m(conn, p.org_id)
            sql = (f"SELECT {COLUMNS}, ST_Distance(geom, {POINT_SQL}) AS distance_m FROM app.crew_alert "
                   f"WHERE {' AND '.join(where)} AND ST_DWithin(geom, {POINT_SQL}, %s) ORDER BY distance_m LIMIT 500")
            args = [lon, lat, *args, lon, lat, radius_m]
        else:
            sql = f"SELECT {COLUMNS} FROM app.crew_alert WHERE {' AND '.join(where)} ORDER BY created_at DESC LIMIT 500"
        rows = await (await conn.execute(sql, args)).fetchall()
    return {"alerts": [render(r, now) for r in rows]}


@router.get("/crew-alerts/credits", operation_id="getCrewAlertCredits")
async def credits(request: Request, p: Principal = Depends(permit("crew_alert.read")),
                  storm_event_id: Annotated[str | None, Query(pattern=r"^stm_[0-9a-f]{32}$")] = None):
    """Per person: alerts reported and alerts cleared (the credit for clearing, APP-ALR-3)."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            """SELECT u.user_id, sum(u.reported)::int AS reported, sum(u.cleared)::int AS cleared FROM (
                 SELECT created_by AS user_id, 1 AS reported, 0 AS cleared FROM app.crew_alert
                   WHERE %(storm)s::text IS NULL OR storm_event_id = %(storm)s
                 UNION ALL
                 SELECT cleared_by, 0, 1 FROM app.crew_alert
                   WHERE cleared_by IS NOT NULL AND (%(storm)s::text IS NULL OR storm_event_id = %(storm)s)) u
               GROUP BY u.user_id ORDER BY cleared DESC, reported DESC""", {"storm": storm_event_id})).fetchall()
    return {"credits": [{"user_id": str(r["user_id"]), "reported": r["reported"], "cleared": r["cleared"],
                         "me": r["user_id"] == p.user_id} for r in rows]}


@router.get("/crew-alerts/{aid}", operation_id="getCrewAlert")
async def get_alert(aid: Aid, request: Request, p: Principal = Depends(permit("crew_alert.read"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        now = await _now(conn)
        row = await (await conn.execute(f"SELECT {COLUMNS} FROM app.crew_alert WHERE id = %s", (aid,))).fetchone()
    if row is None:
        raise not_found("no such crew alert")
    return JSONResponse(render(row, now), headers={"ETag": etag(row["version"])})


@router.post("/crew-alerts/{aid}/clearance", operation_id="clearCrewAlert")
async def clear_alert(aid: Aid, request: Request, p: Principal = Depends(permit("crew_alert.clear")),
                      if_match: Annotated[str | None, Header()] = None):
    raw = await read_json(request, 4 * 1024) if int(request.headers.get("content-length") or 0) else {}
    body: ClearBody = parse(ClearBody, raw)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        now = await _now(conn)
        row = await (await conn.execute(f"SELECT {COLUMNS} FROM app.crew_alert WHERE id = %s FOR UPDATE",
                                        (aid,))).fetchone()
        if row is None:
            raise not_found("no such crew alert")
        if if_match is not None and if_match != etag(row["version"]):
            raise ApiError(412, "precondition_failed", "the alert changed; fetch it again")
        if row["cleared_at"] is not None:
            raise ApiError(409, "already_cleared", "someone already cleared this alert",
                           extra={"alert": render(row, now)})
        if row["expires_at"] <= now:
            raise ApiError(409, "expired", "this alert has already expired")
        row = await (await conn.execute(
            f"""UPDATE app.crew_alert SET cleared_by = %s, cleared_at = now(), version = version + 1
                WHERE id = %s RETURNING {COLUMNS}""", (p.user_id, aid))).fetchone()
        from psycopg.types.json import Jsonb

        await conn.execute(
            """INSERT INTO app.entity_revision (org_id, entity, entity_id, version, actor, changes)
               VALUES (%s, 'crew_alert', %s, %s, %s, %s)""",
            (p.org_id, aid, row["version"], p.user_id,
             Jsonb({"cleared_by": [None, str(p.user_id)], **({"note": [None, body.note]} if body.note else {})})))
        await audit.record(conn, p.org_id, str(p.user_id), "crew_alert.cleared", aid, {"note": body.note},
                           request.state.request_id)
        await notify_near(conn, p.org_id, row["lon"], row["lat"], "crew_alert")
    return JSONResponse(render(row, now), headers={"ETag": etag(row["version"])})
