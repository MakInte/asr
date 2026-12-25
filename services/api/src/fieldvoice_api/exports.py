"""Layer exports (plan 5.2, SRV-RPT-4; T7.34): faults, assets, critical loads, patrol zones and reports as
CSV, GeoJSON, KML, GPX or a zipped Shapefile, for GIS staff, records and handheld GPS units; and device trails.

`GET /exports/{layer}?format=` returns the file as a download. What is in it:

* Rows: what the caller could read through the API anyway. RLS applies (org, territory, restricted
  critical loads), and the caller needs the layer's own permission.
* Columns: a column some roles may not see is left out for them, not blanked: user names need
  `user.read`, an asset's customer count needs `customer_count.read`. `EXPORT_LAYERS` says which.
* Exercise storm events (plan 6.8) are left out unless `storm_event_id` names one.
* Filters: `storm_event_id`, `from`/`to` (when filed or made), `bbox` (lon/lat, WGS 84). At most
  `MAX_ROWS` rows; a bigger export is refused (413) so it can be narrowed.

Every export is audited: layer, format, filters, row count and the columns written.

`GET /exports/trails` (T7.34) writes device trails: in GPX one track per device, a new segment after a gap
of five minutes or a phone restart; in the other formats one point per fix. Trails say where people were,
so they are for oversight roles only (`trail.export`), always within a `from`/`to` window of at most
`TRAIL_MAX_DAYS`, and not for a user limited to some territories: a trail isn't kept by territory, so
such a user could see movements outside theirs. What is in the trail depends on the org: the urgent
lead-in always, the whole shift only with `shift_trail_upload` (SEC-29).
The same layer definitions serve the OGC API Features endpoints (ogc.py).
"""

from __future__ import annotations

import json
import re
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Annotated, Any, Literal

import anyio
from fastapi import APIRouter, Depends, Path, Query, Request, Response
from pydantic import AwareDatetime

from . import audit
from .access import allows, permit
from .db import Principal
from .geoformats import (MEDIA, SUFFIX, Field, Track, TrackPoint, segment_breaks, write_csv, write_geojson,
                         write_gpx, write_kml, write_shapefile)
from .problems import ApiError, not_found
from .summaries import CIRCUIT, STM

router = APIRouter(tags=["exports"])

MAX_ROWS = 200_000


@dataclass(frozen=True)
class Col:
    field: Field
    sql: str
    action: str | None = None   # a permission needed to see this column, beyond the layer's own


@dataclass(frozen=True)
class ExportLayer:
    title: str
    action: str                 # needed to export the layer at all
    cols: tuple[Col, ...]
    source: str                 # FROM ... WHERE ...: the rows, alias `t` for the geometry's table
    geom: str                   # the geometry column, geography
    points: bool                # every feature is a point (CSV gets lon/lat, not WKT)
    time: str | None = None     # what `from`/`to` narrow
    storm: str | None = None    # the storm event column, for `storm_event_id` and exercise exclusion
    order: str = "t.id"
    null_family: str = "points"  # the shapefile a feature with no geometry goes in


def _c(name: str, t: str, sql: str, short: str = "", action: str | None = None) -> Col:
    return Col(Field(name, t, short), sql, action)  # type: ignore[arg-type]


USER = "(SELECT u.display_name FROM app.app_user u WHERE u.id = {})"

EXPORT_LAYERS: dict[str, ExportLayer] = {
    "faults": ExportLayer(
        "Faults", "fault.read",
        (_c("id", "string", "t.id"), _c("hazard_type", "string", "t.hazard_type", "hazard"),
         _c("severity", "string", "t.severity"), _c("status", "string", "t.status"),
         _c("storm_event_id", "string", "t.storm_event_id", "storm_id"),
         _c("asset_id", "string", "t.asset_id"), _c("circuit", "string", "c.name"),
         _c("note", "string", "t.note"), _c("report_id", "string", "t.report_id"),
         _c("duplicate_of", "string", "t.duplicate_of", "dup_of"),
         _c("external_ref", "string", "t.external_ref", "ext_ref"), _c("source", "string", "t.source"),
         _c("created_at", "datetime", "t.created_at", "created"),
         _c("updated_at", "datetime", "t.updated_at", "updated"),
         _c("identified_by", "string", USER.format("t.identified_by"), "ident_by", "user.read"),
         _c("resolved_by", "string", USER.format("t.resolved_by"), "resolv_by", "user.read"),
         _c("verified_by", "string", USER.format("t.verified_by"), "verif_by", "user.read")),
        f"FROM app.hazard_flag t {CIRCUIT.replace('f.asset_id', 't.asset_id')} WHERE true",
        "t.geom", True, time="t.created_at", storm="t.storm_event_id"),
    "assets": ExportLayer(
        "Assets", "asset.read",
        (_c("id", "string", "t.id"), _c("external_id", "string", "t.external_id", "ext_id"),
         _c("asset_type", "string", "t.asset_type", "type"), _c("name", "string", "t.name"),
         _c("parent_id", "string", "t.parent_id"), _c("source", "string", "t.source"),
         _c("customers", "integer", "(SELECT cc.customers FROM app.customer_count cc WHERE cc.asset_id = t.id "
                                    "ORDER BY cc.as_of DESC LIMIT 1)", "customers", "customer_count.read"),
         _c("updated_at", "datetime", "t.updated_at", "updated")),
        "FROM app.asset t WHERE t.retired_at IS NULL", "t.geom", False),
    "critical_loads": ExportLayer(
        "Critical loads", "critical_load.read",
        (_c("id", "string", "t.id"), _c("category", "string", "t.category"), _c("name", "string", "t.name"),
         _c("restricted", "boolean", "t.restricted", "restrict"), _c("asset_id", "string", "t.asset_id"),
         _c("external_id", "string", "t.external_id", "ext_id"), _c("source", "string", "t.source"),
         _c("source_date", "string", "t.source_date::text", "src_date")),
        "FROM app.critical_load t WHERE true", "t.geom", True),
    "patrol_zones": ExportLayer(
        "Patrol zones", "patrol.read",
        (_c("id", "string", "t.id"), _c("name", "string", "t.name"), _c("status", "string", "t.status"),
         _c("storm_event_id", "string", "t.storm_event_id", "storm_id"), _c("crew_id", "string", "t.crew_id"),
         _c("created_at", "datetime", "t.created_at", "created"),
         _c("updated_at", "datetime", "t.updated_at", "updated")),
        "FROM app.patrol_zone t WHERE true", "t.geom", False, time="t.created_at", storm="t.storm_event_id",
        null_family="polygons"),
    # T7.34: the reports' pins (withdrawn ones left out, as on the map); field workers get their own (RLS)
    "reports": ExportLayer(
        "Reports", "report.read",
        (_c("id", "string", "t.id"), _c("type", "string", "t.report_type"), _c("severity", "string", "t.severity"),
         _c("urgent", "boolean", "t.urgent"), _c("review_state", "string", "t.review_state", "review"),
         _c("title", "string", "t.body ->> 'title'"),
         _c("location", "string", "t.body #>> '{location,verdict}'", "loc_kind"),
         _c("spoken_summary", "string", "t.body ->> 'spoken_summary'", "summary"),
         _c("session_id", "string", "t.session_id", "session"),
         _c("author", "string", USER.format("t.user_id"), "author", "user.read"),
         _c("created_at", "datetime", "t.created_at", "created"),
         _c("updated_at", "datetime", "t.updated_at", "updated")),
        "FROM app.report t WHERE t.review_state <> 'withdrawn'", "t.geom", True, time="t.created_at"),
}

BBOX = re.compile(r"^-?\d+(\.\d+)?(,-?\d+(\.\d+)?){3}$")


def visible_cols(spec: ExportLayer, p: Principal, work_functions: frozenset[str] = frozenset()) -> list[Col]:
    return [c for c in spec.cols if c.action is None or allows(p.roles, c.action, work_functions)]


def parse_bbox(raw: str | None) -> tuple[float, float, float, float] | None:
    if raw is None:
        return None
    if not BBOX.match(raw):
        raise ApiError(400, "invalid_request", "bbox is minLon,minLat,maxLon,maxLat")
    a, b, c, d = (float(x) for x in raw.split(","))
    if not (-180 <= a < c <= 180 and -90 <= b < d <= 90):
        raise ApiError(400, "invalid_request", "bbox must have min < max, within -180..180 and -90..90")
    return a, b, c, d


@dataclass
class Filters:
    storm: str | None = None
    start: datetime | None = None
    end: datetime | None = None
    bbox: tuple[float, float, float, float] | None = None
    fid: str | None = None


async def check_filters(conn, spec: ExportLayer, f: Filters) -> bool | None:
    """Validates the filters for this layer; the storm event's `exercise`, or None with no storm."""
    if (f.start or f.end) and spec.time is None:
        raise ApiError(400, "invalid_request", "this layer has no time to narrow by `from`/`to`")
    if f.storm and spec.storm is None:
        raise ApiError(400, "invalid_request", "this layer does not belong to storm events")
    if f.start and f.end and f.end <= f.start:
        raise ApiError(400, "invalid_request", "`to` must be after `from`")
    if not f.storm:
        return None
    row = await (await conn.execute("SELECT exercise FROM app.storm_event WHERE id = %s", (f.storm,))).fetchone()
    if row is None:
        raise not_found("no such storm event")
    return row["exercise"]


def conditions(spec: ExportLayer, f: Filters) -> tuple[str, dict[str, Any]]:
    """The filters as ` AND ...` to append to `spec.source`, and their parameters."""
    where, prm = [], {}
    if spec.storm:
        if f.storm:
            where.append(f"{spec.storm} = %(storm)s")
            prm["storm"] = f.storm
        else:   # plan 6.8: a drill never reaches an export
            where.append(f"NOT EXISTS (SELECT 1 FROM app.storm_event s WHERE s.id = {spec.storm} AND s.exercise)")
    if f.start:
        where.append(f"{spec.time} >= %(start)s")
        prm["start"] = f.start
    if f.end:
        where.append(f"{spec.time} < %(end)s")
        prm["end"] = f.end
    if f.bbox:
        where.append(f"ST_Intersects({spec.geom}, ST_MakeEnvelope(%(x0)s, %(y0)s, %(x1)s, %(y1)s, 4326)::geography)")
        prm.update(zip(("x0", "y0", "x1", "y1"), f.bbox, strict=True))
    if f.fid:
        where.append("t.id = %(fid)s")
        prm["fid"] = f.fid
    return "".join(f" AND {w}" for w in where), prm


def select_sql(spec: ExportLayer, cols: list[Col], f: Filters) -> tuple[str, dict[str, Any]]:
    """The rows' SELECT: the visible columns and the geometry as GeoJSON; `%(limit)s`/`%(offset)s` to bind."""
    where, prm = conditions(spec, f)
    select = ", ".join(f"{c.sql} AS {c.field.name}" for c in cols)
    sql = (f"SELECT {select}, ST_AsGeoJSON({spec.geom}::geometry, 9)::jsonb AS geometry {spec.source}{where}"
           f" ORDER BY {spec.order} LIMIT %(limit)s OFFSET %(offset)s")
    return sql, prm


async def fetch(conn, spec: ExportLayer, cols: list[Col], f: Filters, limit: int, offset: int = 0) -> list[dict]:
    sql, prm = select_sql(spec, cols, f)
    return await (await conn.execute(sql, {**prm, "limit": limit, "offset": offset})).fetchall()


def render(fmt: str, layer: str, spec: ExportLayer, fields: list[Field], rows: list[dict], about: str) -> bytes:
    if fmt == "csv":
        return write_csv(fields, rows, spec.points)
    if fmt == "geojson":
        return write_geojson(fields, rows)
    if fmt == "kml":
        return write_kml(spec.title, fields, rows, about)
    if fmt == "gpx":
        return write_gpx(spec.title, fields, rows, about, time_field="created_at" if spec.time else None)[0]
    return write_shapefile(layer, fields, rows, spec.null_family)


LayerName = Literal["faults", "assets", "critical_loads", "patrol_zones", "reports"]
Format = Literal["csv", "geojson", "kml", "gpx", "shapefile"]


TRAIL_MAX_DAYS = 7
TRAIL_FIELDS = [Field("device_id", "string", "device"), Field("user", "string"),
                Field("t_utc", "datetime", "time"), Field("accuracy_m", "number", "acc_m"),
                Field("speed_mps", "number", "speed"), Field("bearing_deg", "number", "bearing"),
                Field("alt_m", "number"), Field("boot", "integer"), Field("tier", "string")]
TRAIL_SQL = """SELECT t.device_id::text AS device_id, u.display_name AS "user", t.t_utc, t.accuracy_m, t.speed_mps,
                      t.bearing_deg, t.alt_m, t.boot, t.tier, ST_X(t.geom::geometry) AS lon, ST_Y(t.geom::geometry) AS lat
               FROM app.device_trail t JOIN app.device d ON d.id = t.device_id
               LEFT JOIN app.app_user u ON u.id = d.user_id
               WHERE t.t_utc >= %(start)s AND t.t_utc < %(end)s
                 AND (%(device)s::uuid IS NULL OR t.device_id = %(device)s::uuid)
                 AND (%(uid)s::uuid IS NULL OR d.user_id = %(uid)s::uuid)
                 AND (%(x0)s::float8 IS NULL OR ST_Intersects(t.geom,
                      ST_MakeEnvelope(%(x0)s, %(y0)s, %(x1)s, %(y1)s, 4326)::geography))
               ORDER BY t.device_id, t.t_utc, t.boot, t.t_mono_ns LIMIT %(limit)s"""


def trail_tracks(rows: list[dict]) -> list[Track]:
    """One GPX track per device, named for its user where known."""
    by_device: dict[str, list[dict]] = {}
    for r in rows:
        by_device.setdefault(r["device_id"], []).append(r)
    out = []
    for device, pts in by_device.items():
        who = pts[0]["user"] or "device"
        out.append(Track(f"{who} ({device[:8]})", [TrackPoint(p["lon"], p["lat"], p["t_utc"], p["alt_m"]) for p in pts],
                         f"device {device}, {len(pts)} fixes", segment_breaks([(p["t_utc"], p["boot"]) for p in pts])))
    return out


@router.get("/exports/trails", operation_id="exportTrails")
async def export_trails(request: Request, format: Format,
                        start: Annotated[AwareDatetime, Query(alias="from")],
                        end: Annotated[AwareDatetime, Query(alias="to")],
                        p: Principal = Depends(permit("trail.export")),
                        device_id: Annotated[str | None, Query(pattern=r"^[0-9a-f-]{36}$")] = None,
                        user_id: Annotated[str | None, Query(pattern=r"^[0-9a-f-]{36}$")] = None,
                        bbox: str | None = None):
    """Device trails within a window (module doc). In GPX, one track per device; otherwise one point per fix."""
    access = request.state.access
    if access.territory_ids is not None:
        raise ApiError(403, "forbidden", "trails aren't kept by territory, so a user limited to some territories "
                                         "can't export them")
    if end <= start:
        raise ApiError(400, "invalid_request", "`to` must be after `from`")
    if (end - start).total_seconds() > TRAIL_MAX_DAYS * 86400:
        raise ApiError(400, "invalid_request", f"a trail export covers at most {TRAIL_MAX_DAYS} days")
    box = parse_bbox(bbox)
    fields = [f for f in TRAIL_FIELDS if f.name != "user" or allows(p.roles, "user.read", access.work_functions)]
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(TRAIL_SQL, {
            "start": start, "end": end, "device": device_id, "uid": user_id, "limit": MAX_ROWS + 1,
            **dict(zip(("x0", "y0", "x1", "y1"), box or (None,) * 4, strict=True))})).fetchall()
        if len(rows) > MAX_ROWS:
            raise ApiError(413, "export_too_large", f"more than {MAX_ROWS} fixes: narrow it with from/to, "
                                                    "device_id, user_id or bbox")
        made = (await (await conn.execute("SELECT now() AS t")).fetchone())["t"].astimezone(timezone.utc)
        await audit.record(conn, p.org_id, str(p.user_id), "export.download", "trails",
                           {"format": format, "rows": len(rows), "columns": [f.name for f in fields],
                            "devices": len({r["device_id"] for r in rows}), "device_id": device_id,
                            "user_id": user_id, "from": start.isoformat(), "to": end.isoformat(), "bbox": bbox},
                           request.state.request_id)
    if "user" not in {f.name for f in fields}:
        for r in rows:
            r["user"] = None
    about = (f"Rscribe trail export, {len(rows)} fixes from {start.isoformat()} to {end.isoformat()}, "
             f"made {made.isoformat()}")
    if format == "gpx":
        body = (await anyio.to_thread.run_sync(lambda: write_gpx("Trails", [], [], about, trail_tracks(rows))))[0]
    else:
        for r in rows:
            r["geometry"] = {"type": "Point", "coordinates": [r["lon"], r["lat"]]}
            r["id"] = f"{r['device_id'][:8]} {r['t_utc'].astimezone(timezone.utc):%Y-%m-%dT%H:%M:%SZ}"
        spec = ExportLayer("Trails", "trail.export", (), "", "", True, null_family="points")
        body = await anyio.to_thread.run_sync(render, format, "trails", spec, fields, rows, about)
    name = f"rscribe-trails-{made.strftime('%Y%m%dT%H%M%SZ')}.{SUFFIX[format]}"
    return Response(body, media_type=MEDIA[format], headers={
        "Content-Disposition": f'attachment; filename="{name}"', "Cache-Control": "private, no-store",
        "X-Export-Rows": str(len(rows)), "X-Export-Columns": ",".join(f.name for f in fields)})


@router.get("/exports/{layer}", operation_id="exportLayer")
async def export_layer(request: Request, layer: Annotated[LayerName, Path()],
                       format: Format, p: Principal = Depends(permit("export.read")),
                       storm_event_id: Annotated[str | None, Query(pattern=STM)] = None,
                       start: Annotated[AwareDatetime | None, Query(alias="from")] = None,
                       end: Annotated[AwareDatetime | None, Query(alias="to")] = None,
                       bbox: str | None = None):
    spec = EXPORT_LAYERS[layer]
    access = request.state.access
    if not allows(p.roles, spec.action, access.work_functions):
        raise ApiError(403, "forbidden", f"your role can't read {layer}")
    cols = visible_cols(spec, p, access.work_functions)
    f = Filters(storm_event_id, start, end, parse_bbox(bbox))
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        exercise = await check_filters(conn, spec, f)
        rows = await fetch(conn, spec, cols, f, MAX_ROWS + 1)
        if len(rows) > MAX_ROWS:
            raise ApiError(413, "export_too_large",
                           f"more than {MAX_ROWS} rows: narrow it with bbox, storm_event_id or from/to")
        made = (await (await conn.execute("SELECT now() AS t")).fetchone())["t"].astimezone(timezone.utc)
        await audit.record(conn, p.org_id, str(p.user_id), "export.download", layer,
                           {"format": format, "rows": len(rows), "columns": [c.field.name for c in cols],
                            "storm_event_id": storm_event_id, "from": start.isoformat() if start else None,
                            "to": end.isoformat() if end else None, "bbox": bbox}, request.state.request_id)
    for r in rows:
        r["geometry"] = r["geometry"] if isinstance(r["geometry"], dict) else (
            json.loads(r["geometry"]) if r["geometry"] else None)
    note = ("exercise data" if exercise else "exercise storm events left out" if spec.storm and not storm_event_id
            else "")
    about = f"Rscribe export, {len(rows)} features, made {made.isoformat()}" + (f"; {note}" if note else "")
    fields = [c.field for c in cols]
    body = await anyio.to_thread.run_sync(render, format, layer, spec, fields, rows, about)
    name = f"birdseye-{layer}-{made.strftime('%Y%m%dT%H%M%SZ')}.{SUFFIX[format]}"
    return Response(body, media_type=MEDIA[format], headers={
        "Content-Disposition": f'attachment; filename="{name}"', "Cache-Control": "private, no-store",
        "X-Export-Rows": str(len(rows)), "X-Export-Columns": ",".join(fd.name for fd in fields)})
