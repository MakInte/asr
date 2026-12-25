"""Vector tiles and the offline basemap (plan 4.1).

The plan named Martin for tiles. Martin reads Postgres as one service role, so it can't see who is
asking: restricted critical loads, field workers' own-reports-only rule and guest territories (all RLS)
would leak through it. Here the api makes each tile itself with `ST_AsMVT`, in the caller's transaction,
so every tile is exactly what that user's queries would return. Tiles are small and per user
(`Cache-Control: private`); an ETag lets the map revalidate cheaply.

    GET /tiles                          which tile layers the caller may use, with zoom limits and fields
    GET /tiles/{layer}/{z}/{x}/{y}.mvt  one Mapbox Vector Tile (EPSG:3857, extent 4096, 64 px buffer)
    GET /basemap.pmtiles                the offline basemap, a local PMTiles file read with Range requests

Below a layer's `minzoom` the tile is empty (too many features to be useful); a tile holds at most
`MAX_FEATURES` features. At zoom 3 and above the tile's box is densified to 0.1° before it becomes a
geography, so the box's edges follow parallels (a geodesic edge would bow and miss features near it);
below zoom 3 there is no spatial filter at all.
"""

from __future__ import annotations

import hashlib
import os
from dataclasses import dataclass

from fastapi import APIRouter, Depends, Request
from fastapi.responses import FileResponse, Response

from . import publicdata
from .access import allows, permit
from .db import Principal
from .faults import OPEN
from .problems import ApiError, not_found
from .roster import SCOUTER_TILE_SQL, live_positions_on

router = APIRouter(tags=["layers"])

MVT = "application/vnd.mapbox-vector-tile"
EXTENT, BUFFER = 4096, 64
MAX_FEATURES = 50_000
MAX_ZOOM = 22
REPORT_DAYS = 7     # how far back the `reports` and `report_clouds` layers reach


@dataclass(frozen=True)
class Layer:
    action: str          # the permission that reads the layer's rows
    minzoom: int
    fields: dict         # attribute -> type, for the map's styling and the catalogue
    sql: str             # selects `geom` (geometry, 4326) and the fields FROM ... WHERE ... (the box is %(box)s)
    live: bool = False   # the SQL reads %(live_ok)s, the tenant's `live_positions` (D1)


# The faults are read once (each read goes through RLS), then each is added to the cells within 1.5 cells of it:
# x, y and the kernel's distance are in cells of the tile. Mercator stretches the ground by cosh(y / R), which
# is the same for a cell and its kernel, so only the bandwidth in metres needs it.
DENSITY_SQL = f"""
WITH e AS (SELECT ST_XMin(b) AS x0, ST_YMin(b) AS y0, (ST_XMax(b) - ST_XMin(b)) / 32 AS s
           FROM ST_TileEnvelope(%(z)s, %(x)s, %(y)s) b),
f AS MATERIALIZED (
  SELECT ST_Transform(f.geom::geometry, 3857) AS m
  FROM app.hazard_flag f
  WHERE f.status IN ({', '.join(repr(s) for s in OPEN)}, 'remediated')
    AND f.geom && ST_Segmentize(ST_Transform(ST_TileEnvelope(%(z)s, %(x)s, %(y)s, margin => 0.0625), 4326), 0.1)
                  ::geography),
c AS (SELECT i, j, count(*)::int AS n, sum(power(1 - d.u2, 2)) AS w
      FROM e CROSS JOIN f
      CROSS JOIN LATERAL (SELECT (ST_X(f.m) - e.x0) / e.s AS x, (ST_Y(f.m) - e.y0) / e.s AS y) p
      CROSS JOIN LATERAL generate_series(greatest(0, floor(p.x)::int - 2), least(31, floor(p.x)::int + 2)) i
      CROSS JOIN LATERAL generate_series(greatest(0, floor(p.y)::int - 2), least(31, floor(p.y)::int + 2)) j
      CROSS JOIN LATERAL (SELECT (power(p.x - i - 0.5, 2) + power(p.y - j - 0.5, 2)) / 2.25 AS u2) d
      WHERE d.u2 <= 1
      GROUP BY i, j)
SELECT c.n, round((c.w * 3e6 / (pi() * k.h * k.h))::numeric, 3)::float8 AS density,
       ST_Transform(ST_MakeEnvelope(e.x0 + c.i * e.s, e.y0 + c.j * e.s, e.x0 + (c.i + 1) * e.s,
                                    e.y0 + (c.j + 1) * e.s, 3857), 4326)::geography AS geom
FROM c CROSS JOIN e
CROSS JOIN LATERAL (SELECT 1.5 * e.s / cosh((e.y0 + (c.j + 0.5) * e.s) / 6378137) AS h) k"""

# Rscribe T7.30. `verification` uses verification.status_of's names: not_required (the org doesn't ask),
# awaiting (the scouter's check is due), pending_after (urgent: extracted first, the check still to come),
# timed_out (extracted from the raw text) or verified. The group is the report's fault's live group.
REPORTS_SQL = f"""
SELECT r.id, r.review_state,
       CASE WHEN sv.session_id IS NULL THEN 'not_required'
            WHEN sv.mode IS NULL THEN CASE WHEN sv.due_at IS NOT NULL THEN 'awaiting' ELSE 'pending_after' END
            WHEN sv.mode = 'timeout' THEN 'timed_out' ELSE 'verified' END AS verification,
       r.severity, r.report_type, r.urgent, r.placeholder, r.body #>> '{{location,verdict}}' AS verdict,
       f.id AS fault_id, f.status AS fault_status, g.id AS group_id, (g.primary_flag_id = f.id) AS group_primary,
       to_char(r.created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"') AS created_at, r.geom
FROM app.report r
LEFT JOIN app.session_verification sv ON sv.org_id = r.org_id AND sv.session_id = r.session_id
LEFT JOIN app.hazard_flag f ON f.org_id = r.org_id AND f.report_id = r.id
LEFT JOIN app.fault_group g ON g.org_id = f.org_id AND g.id = f.group_id AND g.dissolved_at IS NULL
WHERE r.review_state <> 'withdrawn' AND r.created_at > now() - interval '{REPORT_DAYS} days'
  AND r.geom IS NOT NULL AND {{box:r.geom}}
ORDER BY r.created_at, r.id"""

REPORT_CLOUDS_SQL = f"""
SELECT r.id AS report_id, v.probability, r.body #>> '{{location,verdict}}' AS verdict, r.severity, r.report_type,
       r.urgent, to_char(r.created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"') AS created_at, v.geom
FROM app.report r
CROSS JOIN LATERAL (VALUES (0.95::float8, r.cloud95), (0.68::float8, r.cloud68)) v(probability, geom)
WHERE r.review_state <> 'withdrawn' AND r.created_at > now() - interval '{REPORT_DAYS} days'
  AND v.geom IS NOT NULL AND {{box:r.cloud95}}
ORDER BY r.created_at, r.id, v.probability DESC"""

TILE_LAYERS: dict[str, Layer] = {
    "assets": Layer("asset.read", 11, {"id": "string", "asset_type": "string", "name": "string", "source": "string",
                                       "parent_id": "string"},
                    """SELECT a.id, a.asset_type, a.name, a.source, a.parent_id, a.geom FROM app.asset a
                       WHERE a.retired_at IS NULL AND a.geom IS NOT NULL AND {box:a.geom}"""),
    # `created_at` (when it was filed, UTC) lets the console's timeline brush filter faults (FUR §7.1, T7.24).
    "faults": Layer("fault.read", 0, {"id": "string", "status": "string", "severity": "string",
                                      "hazard_type": "string", "storm_event_id": "string", "asset_id": "string",
                                      "created_at": "string"},
                    f"""SELECT f.id, f.status, f.severity, f.hazard_type, f.storm_event_id, f.asset_id,
                               to_char(f.created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"') AS created_at,
                               f.geom
                        FROM app.hazard_flag f
                        WHERE f.status IN ({', '.join(repr(s) for s in OPEN)}, 'remediated') AND {{box:f.geom}}"""),
    "critical_loads": Layer("critical_load.read", 6, {"id": "string", "category": "string", "name": "string",
                                                      "restricted": "boolean", "source": "string"},
                            """SELECT c.id, c.category, c.name, c.restricted, c.source, c.geom FROM app.critical_load c
                               WHERE {box:c.geom}"""),
    "customer_counts": Layer("customer_count.read", 8, {"asset_id": "string", "asset_type": "string",
                                                        "customers": "number", "as_of": "string"},
                             """SELECT a.id AS asset_id, a.asset_type, cc.customers, cc.as_of::text AS as_of,
                                       ST_PointOnSurface(a.geom::geometry)::geography AS geom
                                FROM app.customer_count cc JOIN app.asset a ON a.id = cc.asset_id
                                WHERE a.retired_at IS NULL AND a.geom IS NOT NULL AND {box:a.geom}"""),
    "crew_alerts": Layer("crew_alert.read", 0, {"id": "string", "alert_type": "string", "storm_event_id": "string"},
                         """SELECT x.id, x.alert_type, x.storm_event_id, x.geom FROM app.crew_alert x
                            WHERE x.cleared_at IS NULL AND x.expires_at > now() AND {box:x.geom}"""),
    "patrol_zones": Layer("patrol.read", 6, {"id": "string", "name": "string", "status": "string",
                                             "storm_event_id": "string", "crew_id": "string"},
                          """SELECT z.id, z.name, z.status, z.storm_event_id, z.crew_id, z.geom FROM app.patrol_zone z
                             WHERE z.status <> 'closed' AND {box:z.geom}"""),
    "weather": Layer("weather.read", 0, {"layer_id": "string", "layer_name": "string", "kind": "string",
                                          "n": "number"},
                     """SELECT w.layer_id, l.name AS layer_name, l.kind, w.n, w.properties, w.geom FROM app.weather_feature w
                        JOIN app.weather_layer l ON l.id = w.layer_id
                        WHERE l.retired_at IS NULL AND {box:w.geom}"""),
    # Rscribe T7.15: scouters on shift, at a live fix only while `live_positions` is on (D1), else at their
    # latest report; `age_s` drives the age ring. No trails.
    "scouters": Layer("roster.read", 0, {"user_id": "string", "display_name": "string", "state": "string",
                                         "stale": "boolean", "position_source": "string", "fix_at": "string",
                                         "age_s": "number"},
                      SCOUTER_TILE_SQL, live=True),
    # Rscribe T7.23: fault density (faults per km², quartic kernel) on a 32 x 32 grid per tile; the kernel's
    # bandwidth is 1.5 grid cells on the ground. The faults the `faults` layer shows. analysis.py has the
    # filtered version.
    "fault_density": Layer("analysis.read", 6, {"n": "number", "density": "number"}, DENSITY_SQL),
    # Rscribe T7.30: reports from the last 7 days at their pin or cloud's most likely point, beside the faults
    # they filed; withdrawn ones left out, unplaced ones have no point. RLS: a field worker sees their own.
    "reports": Layer("report.read", 0, {"id": "string", "review_state": "string", "verification": "string",
                                        "severity": "string", "report_type": "string", "urgent": "boolean",
                                        "placeholder": "boolean", "verdict": "string", "fault_id": "string",
                                        "fault_status": "string", "group_id": "string", "group_primary": "boolean",
                                        "created_at": "string"}, REPORTS_SQL),
    # Rscribe T7.29: each report's location cloud as two features, the 95 % region and then the 68 % one inside
    # it (drawn in that order), with `probability` 0.95 / 0.68 for the map's gradient. Pins have small rings
    # too; `verdict` lets the map draw only clouds. Reports from the last 7 days that aren't withdrawn; a pin
    # moved by hand has no regions, so it has no rings, and
    # a report whose 95 % region didn't parse is left out (the box is matched on it, by its GIST index). RLS: a field worker sees only their own reports.
    "report_clouds": Layer("report.read", 6, {"report_id": "string", "probability": "number", "verdict": "string",
                                              "severity": "string", "report_type": "string", "urgent": "boolean",
                                              "created_at": "string"}, REPORT_CLOUDS_SQL),
    # Rscribe T7.33: public data, apart from the utility's own counts. Counties below zoom 10, blocks (points)
    # from 10; `estimate` is housing units scaled to EAGLE-I's modelled customers where the county has them.
    "public_customer_estimate": Layer("layer.read", 4, publicdata.ESTIMATE_FIELDS, publicdata.ESTIMATE_SQL),
    # EAGLE-I county outages over the 12 months up to the newest month imported.
    "outage_history": Layer("layer.read", 4, publicdata.HISTORY_FIELDS, publicdata.HISTORY_SQL),
}

# The tile's box, as a geography densified along its parallels; `margin` covers the render buffer.
BOX_SQL = ("ST_Segmentize(ST_Transform(ST_TileEnvelope(%(z)s, %(x)s, %(y)s, margin => %(margin)s), 4326), 0.1)"
           "::geography")


def tile_sql(layer: str, z: int) -> str:
    spec = TILE_LAYERS[layer]
    inner = spec.sql
    while "{box:" in inner:
        i = inner.index("{box:")
        j = inner.index("}", i)
        col = inner[i + 5:j]
        inner = inner[:i] + (f"{col} && {BOX_SQL}" if z >= 3 else "true") + inner[j + 1:]
    cols = ", ".join(f"t.{c}" for c in spec.fields) + (", t.properties" if layer == "weather" else "")
    return f"""SELECT ST_AsMVT(m, %(name)s, {EXTENT}, 'geom') AS tile FROM (
                 SELECT {cols},
                        ST_AsMVTGeom(ST_Transform(t.geom::geometry, 3857), ST_TileEnvelope(%(z)s, %(x)s, %(y)s),
                                     {EXTENT}, {BUFFER}, true) AS geom
                 FROM ({inner} LIMIT {MAX_FEATURES}) t) m
               WHERE m.geom IS NOT NULL"""


def visible(p: Principal) -> list[str]:
    return [name for name, spec in TILE_LAYERS.items() if allows(p.roles, spec.action)]


@router.get("/tiles", operation_id="listTileLayers")
async def list_tile_layers(request: Request, p: Principal = Depends(permit("layer.read"))):
    """The tile layers this caller may use (TileJSON-like), and the basemap if one is installed."""
    s = request.app.state.settings
    layers = [{"id": name, "minzoom": TILE_LAYERS[name].minzoom, "maxzoom": MAX_ZOOM,
               "tiles": [f"/api/v1/tiles/{name}/{{z}}/{{x}}/{{y}}.mvt"], "fields": TILE_LAYERS[name].fields}
              for name in visible(p)]
    basemap = ({"href": "/api/v1/basemap.pmtiles", "attribution": s.basemap_attribution,
                "bytes": os.path.getsize(s.basemap_path)}
               if s.basemap_path and os.path.isfile(s.basemap_path) else None)
    return {"layers": layers, "basemap": basemap}


@router.get("/tiles/{layer}/{z}/{x}/{y}.mvt", operation_id="getTile")
async def get_tile(request: Request, layer: str, z: int, x: int, y: int,
                   p: Principal = Depends(permit("layer.read"))):
    spec = TILE_LAYERS.get(layer)
    if spec is None:
        raise not_found("no such tile layer")
    if not allows(p.roles, spec.action):
        raise ApiError(403, "forbidden", "this layer is not available to your roles")
    if not (0 <= z <= MAX_ZOOM and 0 <= x < 2 ** z and 0 <= y < 2 ** z):
        raise ApiError(400, "invalid_tile", "z must be 0..22 and x, y 0..2^z - 1")
    tile = b""
    if z >= spec.minzoom:
        async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
            args = {"name": layer, "z": z, "x": x, "y": y, "margin": BUFFER / EXTENT}
            if spec.live:
                args["live_ok"] = await live_positions_on(conn, p.org_id)
            row = await (await conn.execute(tile_sql(layer, z), args)).fetchone()
        tile = bytes(row["tile"] or b"")
    etag = '"' + hashlib.sha256(tile).hexdigest()[:32] + '"'
    headers = {"ETag": etag, "Cache-Control": "private, max-age=15", "Vary": "Authorization"}
    if request.headers.get("if-none-match") == etag:
        return Response(status_code=304, headers=headers)
    return Response(tile, media_type=MVT, headers=headers)


@router.get("/basemap.pmtiles", operation_id="getBasemap")
async def get_basemap(request: Request, p: Principal = Depends(permit("layer.read"))):
    """The installed offline basemap. MapLibre's PMTiles protocol reads it in byte ranges (206)."""
    path = request.app.state.settings.basemap_path
    if not path or not os.path.isfile(path):
        raise ApiError(404, "no_basemap", "no basemap is installed (setting FV_BASEMAP_PATH)")
    st = os.stat(path)
    tag = f'"{st.st_size:x}-{st.st_mtime_ns:x}"'   # a new archive is a new file: size and time say so
    headers = {"Cache-Control": "private, max-age=86400", "ETag": tag}
    if request.headers.get("if-none-match") == tag:
        return Response(status_code=304, headers=headers)
    return FileResponse(path, media_type="application/vnd.pmtiles", headers=headers, stat_result=st)
