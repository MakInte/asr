"""Patrol zones and patrol coverage (plan 4.3, 4.8; WEB-3, T6.24, X5, T6.41).

A supervisor draws zones (GeoJSON polygons) within a storm event and assigns each to a crew. Zones are
versioned: every change needs `If-Match` and is an `entity_revision`. Everyone may read them; crews see
where they are to patrol.

Coverage: the share of a zone's spans (assets of type `span` whose geometry lies in the zone) that a
member of the zone's crew passed within `buffer_ft` feet, from the device trails uploaded while they
were on that crew and since the storm began. A span counts once whoever passed it. Without spans in the
register the share is null and says so.
"""

from __future__ import annotations

import json
from typing import Annotated, Any, Literal

from fastapi import APIRouter, Depends, Header, Path, Query, Request
from fastapi.responses import JSONResponse
from pydantic import Field

from . import audit
from .access import permit
from .db import Principal
from .events import emit
from .faults import _Closed, parse
from .operations import _match, revision
from .problems import ApiError, not_found
from .report_store import etag
from .sessions import read_json

router = APIRouter(tags=["patrol"])

PZ = r"^pz_[0-9a-f]{32}$"
ZoneId = Annotated[str, Path(pattern=PZ)]
FOOT_M = 0.3048
MAX_VERTICES = 5000


class ZoneBody(_Closed):
    storm_event_id: Annotated[str, Field(pattern=r"^stm_[0-9a-f]{32}$")]
    name: Annotated[str, Field(min_length=1, max_length=100)]
    geometry: dict[str, Any]
    crew_id: Annotated[str, Field(pattern=r"^crw_[0-9a-f]{32}$")] | None = None


class ZonePatch(_Closed):
    name: Annotated[str, Field(min_length=1, max_length=100)] | None = None
    geometry: dict[str, Any] | None = None
    crew_id: Annotated[str, Field(pattern=r"^crw_[0-9a-f]{32}$")] | None = None
    clear_crew: bool = False
    status: Literal["open", "assigned", "patrolled", "closed"] | None = None


COLS = """id, version, storm_event_id, name, ST_AsGeoJSON(geom::geometry, 7)::jsonb AS geometry, crew_id, status,
          created_by, created_at, updated_at"""


def view(r) -> dict:
    return {"id": r["id"], "version": r["version"], "storm_event_id": r["storm_event_id"], "name": r["name"],
            "geometry": r["geometry"], "crew_id": r["crew_id"], "status": r["status"],
            "created_by": str(r["created_by"]), "created_at": r["created_at"].isoformat(),
            "updated_at": r["updated_at"].isoformat()}


def polygons(geo: dict[str, Any]) -> str:
    """A Polygon or MultiPolygon (or a Feature of one) as MultiPolygon GeoJSON; 422 otherwise."""
    g = geo.get("geometry") if geo.get("type") == "Feature" else geo
    if not isinstance(g, dict) or g.get("type") not in ("Polygon", "MultiPolygon"):
        raise ApiError(422, "invalid_geometry", "a zone is a Polygon or MultiPolygon")
    coords = [g["coordinates"]] if g["type"] == "Polygon" else g["coordinates"]
    try:
        n = sum(len(ring) for poly in coords for ring in poly)
    except TypeError:
        raise ApiError(422, "invalid_geometry", "the coordinates are not polygons") from None
    if n > MAX_VERTICES:
        raise ApiError(422, "invalid_geometry", f"at most {MAX_VERTICES} vertices")
    return json.dumps({"type": "MultiPolygon", "coordinates": coords})


GEOM_SQL = "ST_Multi(ST_MakeValid(ST_SetSRID(ST_GeomFromGeoJSON(%s), 4326)))::geography"


async def _geom_ok(conn, geojson: str) -> None:
    try:
        async with conn.transaction():
            row = await (await conn.execute(
                "SELECT GeometryType(ST_Multi(ST_MakeValid(ST_SetSRID(ST_GeomFromGeoJSON(%s), 4326)))) AS t, "
                "ST_Area(ST_SetSRID(ST_GeomFromGeoJSON(%s), 4326)::geography) AS a", (geojson, geojson))).fetchone()
    except Exception as e:  # noqa: BLE001 - PostGIS refuses what it can't parse
        raise ApiError(422, "invalid_geometry", f"not a polygon PostGIS can read: {str(e).splitlines()[0]}") from None
    if row["t"] != "MULTIPOLYGON" or not row["a"]:
        raise ApiError(422, "invalid_geometry", "the polygon is empty or not simple")


async def _crew_ok(conn, crew_id: str | None) -> None:
    if crew_id and await (await conn.execute("SELECT 1 FROM app.crew WHERE id = %s AND active",
                                             (crew_id,))).fetchone() is None:
        raise ApiError(422, "unknown_crew", "no such active crew")


async def _announce(conn, org_id) -> None:
    await emit(conn, org_id, "dashboard", "work_order")
    await emit(conn, org_id, "device", "patrol_zone")    # the phones' offline maps fetch `mine` (T8.3)


@router.post("/patrol-zones", operation_id="createPatrolZone")
async def create_zone(request: Request, p: Principal = Depends(permit("patrol.manage"))):
    body: ZoneBody = parse(ZoneBody, await read_json(request, 512 * 1024))
    geo = polygons(body.geometry)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        if await (await conn.execute("SELECT 1 FROM app.storm_event WHERE id = %s",
                                     (body.storm_event_id,))).fetchone() is None:
            raise ApiError(422, "unknown_storm_event", "no such storm event")
        await _crew_ok(conn, body.crew_id)
        await _geom_ok(conn, geo)
        row = await (await conn.execute(
            f"""INSERT INTO app.patrol_zone (org_id, storm_event_id, name, geom, crew_id, status, created_by)
                VALUES (%s, %s, %s, {GEOM_SQL}, %s, %s, %s) RETURNING {COLS}""",
            (p.org_id, body.storm_event_id, body.name, geo, body.crew_id,
             "assigned" if body.crew_id else "open", p.user_id))).fetchone()
        await revision(conn, p.org_id, "patrol_zone", row["id"], 1, p.user_id,
                       {"name": [None, body.name], "crew_id": [None, body.crew_id], "status": [None, row["status"]]})
        await audit.record(conn, p.org_id, str(p.user_id), "patrol_zone.created", row["id"],
                           {"storm_event_id": body.storm_event_id}, request.state.request_id)
        await _announce(conn, p.org_id)
    return JSONResponse(view(row), status_code=201, headers={"ETag": etag(row["version"])})


@router.get("/patrol-zones", operation_id="listPatrolZones")
async def list_zones(request: Request, p: Principal = Depends(permit("patrol.read")),
                     storm_event_id: Annotated[str | None, Query(pattern=r"^stm_[0-9a-f]{32}$")] = None,
                     crew_id: Annotated[str | None, Query(pattern=r"^crw_[0-9a-f]{32}$")] = None,
                     mine: bool = False):
    """`mine`: only the zones of the crews the caller is on now (the phone's offline map, T8.3)."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            f"""SELECT {COLS} FROM app.patrol_zone WHERE (%(s)s::text IS NULL OR storm_event_id = %(s)s)
                AND (%(c)s::text IS NULL OR crew_id = %(c)s)
                AND (NOT %(mine)s OR crew_id IN (SELECT crew_id FROM app.crew_member
                                                 WHERE user_id = %(u)s AND left_at IS NULL))
                ORDER BY name, id LIMIT 1000""",
            {"s": storm_event_id, "c": crew_id, "mine": mine, "u": p.user_id})).fetchall()
    return {"zones": [view(r) for r in rows]}


@router.get("/patrol-zones/{zone_id}", operation_id="getPatrolZone")
async def get_zone(zone_id: ZoneId, request: Request, p: Principal = Depends(permit("patrol.read"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(f"SELECT {COLS} FROM app.patrol_zone WHERE id = %s", (zone_id,))).fetchone()
        if row is None:
            raise not_found("no such patrol zone")
        revs = await (await conn.execute(
            "SELECT version, actor, changes, created_at FROM app.entity_revision WHERE entity = 'patrol_zone' "
            "AND entity_id = %s ORDER BY version", (zone_id,))).fetchall()
    return JSONResponse({**view(row), "revisions": [
        {"version": r["version"], "actor": str(r["actor"]) if r["actor"] else None, "changes": r["changes"],
         "at": r["created_at"].isoformat()} for r in revs]}, headers={"ETag": etag(row["version"])})


@router.patch("/patrol-zones/{zone_id}", operation_id="updatePatrolZone")
async def update_zone(zone_id: ZoneId, request: Request, p: Principal = Depends(permit("patrol.manage")),
                      if_match: Annotated[str | None, Header()] = None):
    body: ZonePatch = parse(ZonePatch, await read_json(request, 512 * 1024))
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(f"SELECT {COLS} FROM app.patrol_zone WHERE id = %s FOR UPDATE",
                                        (zone_id,))).fetchone()
        if row is None:
            raise not_found("no such patrol zone")
        _match(if_match, row["version"])
        changes: dict[str, list] = {}
        crew = None if body.clear_crew else (body.crew_id or row["crew_id"])
        await _crew_ok(conn, body.crew_id)
        status = body.status or ("assigned" if crew and row["status"] == "open" else
                                 "open" if not crew and row["status"] == "assigned" else row["status"])
        for k, new in (("name", body.name or row["name"]), ("crew_id", crew), ("status", status)):
            if new != row[k]:
                changes[k] = [row[k], new]
        geo = None
        if body.geometry is not None:
            geo = polygons(body.geometry)
            await _geom_ok(conn, geo)
            changes["geometry"] = ["(previous)", "(redrawn)"]
        if not changes:
            return JSONResponse(view(row), headers={"ETag": etag(row["version"])})
        row = await (await conn.execute(
            f"""UPDATE app.patrol_zone SET name = %s, crew_id = %s, status = %s,
                    geom = CASE WHEN %s::text IS NULL THEN geom ELSE {GEOM_SQL.replace('%s', '%s::text')} END,
                    version = version + 1, updated_at = now() WHERE id = %s RETURNING {COLS}""",
            (body.name or row["name"], crew, status, geo, geo, zone_id))).fetchone()
        await revision(conn, p.org_id, "patrol_zone", zone_id, row["version"], p.user_id, changes)
        await audit.record(conn, p.org_id, str(p.user_id), "patrol_zone.changed", zone_id, {"fields": sorted(changes)},
                           request.state.request_id)
        await _announce(conn, p.org_id)
    return JSONResponse(view(row), headers={"ETag": etag(row["version"])})


COVERAGE_SQL = """
WITH zone AS (SELECT z.id, z.geom, z.crew_id, s.started_at FROM app.patrol_zone z
              JOIN app.storm_event s ON s.id = z.storm_event_id WHERE z.id = %(zone)s),
spans AS (SELECT a.id, a.geom FROM app.asset a, zone
          WHERE a.asset_type = 'span' AND a.retired_at IS NULL AND ST_Intersects(a.geom, zone.geom)),
trail AS (SELECT t.geom FROM zone
          JOIN app.crew_member m ON m.crew_id = zone.crew_id
          JOIN app.device d ON d.user_id = m.user_id
          JOIN app.device_trail t ON t.device_id = d.id
          WHERE t.t_utc >= greatest(m.joined_at, zone.started_at) AND t.t_utc <= coalesce(m.left_at, now())
            AND ST_DWithin(t.geom, zone.geom, %(buf)s))
SELECT (SELECT count(*) FROM spans) AS total,
       (SELECT count(*) FROM spans s WHERE EXISTS (SELECT 1 FROM trail WHERE ST_DWithin(s.geom, trail.geom, %(buf)s)))
         AS patrolled,
       (SELECT count(*) FROM trail) AS points"""


@router.get("/patrol-zones/{zone_id}/coverage", operation_id="getPatrolCoverage")
async def coverage(zone_id: ZoneId, request: Request, p: Principal = Depends(permit("patrol.read")),
                   buffer_ft: Annotated[float, Query(gt=0, le=1000)] = 100):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        zone = await (await conn.execute("SELECT crew_id FROM app.patrol_zone WHERE id = %s", (zone_id,))).fetchone()
        if zone is None:
            raise not_found("no such patrol zone")
        row = await (await conn.execute(COVERAGE_SQL, {"zone": zone_id, "buf": buffer_ft * FOOT_M})).fetchone()
    total, done = row["total"], row["patrolled"]
    return {"zone_id": zone_id, "crew_id": zone["crew_id"], "buffer_ft": buffer_ft, "spans": total,
            "spans_patrolled": done, "trail_points": row["points"],
            "share": round(done / total, 4) if total else None,
            "note": None if total else "no spans of this zone are in the asset register"}
