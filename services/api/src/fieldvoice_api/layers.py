"""Map layers (plan 4.6): weather overlays imported by hand, customer counts, and the layer catalogue.

Weather: the appliance fetches nothing. A supervisor or admin uploads a GeoJSON FeatureCollection they
got themselves (an NWS warning polygon, a forecaster's wind swath, a hurricane track) with its source and
issue time (`POST /weather-layers`); the map lists the current ones (`GET /weather-layers`), draws one
(`GET /weather-layers/{wx_id}`) and a manager retires it when it is out of date (`DELETE`, kept for the
record). Geometry is checked here (types, coordinate ranges, size) and then by PostGIS (`ST_IsValid`).

Customer counts: the customers behind each circuit or transformer, from the utility's CIS export, as
points on the asset (`GET /customer-counts`), for supervisors, admins and auditors only.

Catalogue: `GET /layers` lists the layers the caller's roles may see, each with where to get it, how many
features it has (as the caller sees them: restricted critical loads are counted only for oversight
roles, by RLS) and its sources and their dates, so the map can say how old each layer is.
"""

from __future__ import annotations

import math
from typing import Annotated, Any

from fastapi import APIRouter, Depends, Path, Query, Request
from fastapi.responses import JSONResponse
from psycopg.types.json import Jsonb
from pydantic import AwareDatetime, Field

from . import audit, feed, imagery, publicdata
from .access import allows, permit
from .assets import parse_bbox
from .db import Principal
from .faults import _Closed, parse
from .problems import ApiError, not_found
from .sessions import read_json

router = APIRouter(tags=["layers"])

WX = r"^wx_[0-9a-f]{32}$"
WxId = Annotated[str, Path(pattern=WX)]
MAX_FEATURES = 5000
MAX_POSITIONS = 500_000
MAX_BODY = 16 * 1024 * 1024
MAX_PROPERTIES = 50
GEOMETRY_DEPTH = {"Point": 0, "MultiPoint": 1, "LineString": 1, "MultiLineString": 2, "Polygon": 2,
                  "MultiPolygon": 3}


class WeatherBody(_Closed):
    name: Annotated[str, Field(min_length=1, max_length=200)]
    kind: Annotated[str, Field(pattern=r"^[a-z][a-z0-9_]{0,31}$")]
    source: Annotated[str, Field(min_length=1, max_length=100)]
    issued_at: AwareDatetime
    valid_from: AwareDatetime | None = None
    valid_to: AwareDatetime | None = None
    storm_event_id: Annotated[str, Field(pattern=r"^stm_[0-9a-f]{32}$")] | None = None
    features: dict[str, Any]


def _bad(msg: str) -> ApiError:
    return ApiError(422, "invalid_features", msg)


def _positions(coords: Any, depth: int, where: str) -> int:
    """Check nesting, numbers and ranges; return how many positions there are."""
    if not isinstance(coords, list):
        raise _bad(f"{where}: coordinates must be an array")
    if depth == 0:
        if not 2 <= len(coords) <= 3 or not all(
                isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v) for v in coords):
            raise _bad(f"{where}: a position is 2 or 3 numbers")
        if not (-180 <= coords[0] <= 180 and -90 <= coords[1] <= 90):
            raise _bad(f"{where}: position out of range (lon, lat in WGS 84)")
        return 1
    if not coords:
        raise _bad(f"{where}: empty coordinates")
    return sum(_positions(c, depth - 1, where) for c in coords)


def check_features(fc: dict) -> list[dict]:
    """The features of a GeoJSON FeatureCollection, normalised to {geometry, properties}; 422 on anything
    else. Properties are kept only as scalars, so a layer can't smuggle markup or nested blobs."""
    if fc.get("type") != "FeatureCollection" or not isinstance(fc.get("features"), list):
        raise _bad("features must be a GeoJSON FeatureCollection")
    feats = fc["features"]
    if not 1 <= len(feats) <= MAX_FEATURES:
        raise _bad(f"a layer has 1 to {MAX_FEATURES} features")
    out, total = [], 0
    for i, f in enumerate(feats):
        where = f"features[{i}]"
        if not isinstance(f, dict) or f.get("type") != "Feature" or not isinstance(f.get("geometry"), dict):
            raise _bad(f"{where}: not a Feature with a geometry")
        g = f["geometry"]
        if g.get("type") not in GEOMETRY_DEPTH:
            raise _bad(f"{where}: geometry type must be one of {', '.join(GEOMETRY_DEPTH)}")
        total += _positions(g.get("coordinates"), GEOMETRY_DEPTH[g["type"]], where)
        if total > MAX_POSITIONS:
            raise _bad(f"a layer has at most {MAX_POSITIONS} positions")
        props = f.get("properties") or {}
        if not isinstance(props, dict) or len(props) > MAX_PROPERTIES:
            raise _bad(f"{where}: properties must be an object of at most {MAX_PROPERTIES} entries")
        for k, v in props.items():
            if len(k) > 64 or not (v is None or isinstance(v, (bool, int, float)) or
                                   (isinstance(v, str) and len(v) <= 500)):
                raise _bad(f"{where}: property {k[:64]!r} must be a short string, a number, true/false or null")
            if isinstance(v, float) and not math.isfinite(v):
                raise _bad(f"{where}: property {k[:64]!r} is not a finite number")
        out.append({"geometry": {"type": g["type"], "coordinates": g["coordinates"]}, "properties": props})
    return out


def _iso(v):
    return v.isoformat() if v else None


LAYER_COLS = """id, name, kind, source, issued_at, valid_from, valid_to, storm_event_id, feature_count, created_by,
                created_at, retired_at, pull"""


def layer_view(r) -> dict:
    return {"id": r["id"], "name": r["name"], "kind": r["kind"], "source": r["source"],
            "issued_at": _iso(r["issued_at"]), "valid_from": _iso(r["valid_from"]), "valid_to": _iso(r["valid_to"]),
            "storm_event_id": r["storm_event_id"], "feature_count": r["feature_count"],
            "created_by": str(r["created_by"]) if r["created_by"] else None, "created_at": _iso(r["created_at"]),
            "retired_at": _iso(r["retired_at"]), "pull": r.get("pull"), "href": f"/api/v1/weather-layers/{r['id']}"}


# ---- weather -------------------------------------------------------------------------------------------------


@router.post("/weather-layers", operation_id="importWeatherLayer")
async def import_weather(request: Request, p: Principal = Depends(permit("weather.import"))):
    body: WeatherBody = parse(WeatherBody, await read_json(request, MAX_BODY))
    if body.valid_from and body.valid_to and body.valid_to <= body.valid_from:
        raise ApiError(422, "invalid_request", "valid_to must be after valid_from")
    feats = check_features(body.features)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        if body.storm_event_id and await (await conn.execute(
                "SELECT 1 FROM app.storm_event WHERE id = %s", (body.storm_event_id,))).fetchone() is None:
            raise ApiError(422, "unknown_storm_event", "no such storm event")
        bad = await (await conn.execute(
            """SELECT f.n - 1 AS i, ST_IsValidReason(ST_GeomFromGeoJSON(f.g -> 'geometry')) AS why
               FROM jsonb_array_elements(%s::jsonb) WITH ORDINALITY f(g, n)
               WHERE NOT ST_IsValid(ST_GeomFromGeoJSON(f.g -> 'geometry')) ORDER BY f.n LIMIT 1""",
            (Jsonb(feats),))).fetchone()
        if bad:
            raise _bad(f"features[{bad['i']}]: invalid geometry: {bad['why']}")
        row = await (await conn.execute(
            f"""INSERT INTO app.weather_layer (org_id, name, kind, source, issued_at, valid_from, valid_to,
                                               storm_event_id, feature_count, created_by)
                VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s) RETURNING {LAYER_COLS}""",
            (p.org_id, body.name, body.kind, body.source, body.issued_at, body.valid_from, body.valid_to,
             body.storm_event_id, len(feats), p.user_id))).fetchone()
        await conn.execute(
            """INSERT INTO app.weather_feature (org_id, layer_id, n, geom, properties)
               SELECT %s, %s, f.n - 1, ST_GeomFromGeoJSON(f.g -> 'geometry')::geography, f.g -> 'properties'
               FROM jsonb_array_elements(%s::jsonb) WITH ORDINALITY f(g, n)""",
            (p.org_id, row["id"], Jsonb(feats)))
        await audit.record(conn, p.org_id, str(p.user_id), "weather.imported", row["id"],
                           {"name": body.name, "kind": body.kind, "source": body.source,
                            "issued_at": body.issued_at.isoformat(), "features": len(feats)},
                           request.state.request_id)
        await feed.weather_alert(conn, p.org_id, row, p.user_id)   # T7.14
    return JSONResponse(layer_view(row), status_code=201)


@router.get("/weather-layers", operation_id="listWeatherLayers")
async def list_weather(request: Request, p: Principal = Depends(permit("weather.read")),
                       storm_event_id: Annotated[str | None, Query(pattern=r"^stm_[0-9a-f]{32}$")] = None,
                       include_retired: bool = False):
    """Newest issued first; retired layers only when asked."""
    sql = f"SELECT {LAYER_COLS} FROM app.weather_layer WHERE (%s OR retired_at IS NULL)"
    args: list = [include_retired]
    if storm_event_id:
        sql += " AND storm_event_id = %s"
        args.append(storm_event_id)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(sql + " ORDER BY issued_at DESC, id LIMIT 500", args)).fetchall()
    return {"layers": [layer_view(r) for r in rows]}


@router.get("/weather-layers/{wx_id}", operation_id="getWeatherLayer")
async def get_weather(request: Request, wx_id: WxId, p: Principal = Depends(permit("weather.read")),
                      bbox: str | None = None):
    """The layer as a GeoJSON FeatureCollection, with its metadata under `layer`; `bbox` clips it to the
    features that meet the box."""
    box = parse_bbox(bbox)
    sql = """SELECT n, ST_AsGeoJSON(geom, 7)::jsonb AS geometry, properties FROM app.weather_feature
             WHERE layer_id = %(id)s"""
    args: dict = {"id": wx_id}
    if box:
        sql += " AND ST_Intersects(geom, ST_MakeEnvelope(%(x1)s, %(y1)s, %(x2)s, %(y2)s, 4326)::geography)"
        args |= dict(zip(("x1", "y1", "x2", "y2"), box, strict=True))
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        layer = await (await conn.execute(f"SELECT {LAYER_COLS} FROM app.weather_layer WHERE id = %s",
                                          (wx_id,))).fetchone()
        if layer is None:
            raise not_found("no such weather layer")
        rows = await (await conn.execute(sql + " ORDER BY n", args)).fetchall()
    return {"type": "FeatureCollection", "layer": layer_view(layer),
            "features": [{"type": "Feature", "id": r["n"], "geometry": r["geometry"], "properties": r["properties"]}
                         for r in rows]}


@router.delete("/weather-layers/{wx_id}", operation_id="retireWeatherLayer")
async def retire_weather(request: Request, wx_id: WxId, p: Principal = Depends(permit("weather.import"))):
    """Take it off the map. The layer and its features are kept (and still readable by id) for the record;
    retiring twice changes nothing."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(
            f"""UPDATE app.weather_layer SET retired_at = now() WHERE id = %s AND retired_at IS NULL
                RETURNING {LAYER_COLS}""",
            (wx_id,))).fetchone()
        if row is not None:
            await audit.record(conn, p.org_id, str(p.user_id), "weather.retired", wx_id, None, request.state.request_id)
        else:
            row = await (await conn.execute(f"SELECT {LAYER_COLS} FROM app.weather_layer WHERE id = %s",
                                            (wx_id,))).fetchone()
            if row is None:
                raise not_found("no such weather layer")
    return layer_view(row)


# ---- customer counts -------------------------------------------------------------------------------------------


@router.get("/customer-counts", operation_id="listCustomerCounts")
async def list_customer_counts(request: Request, p: Principal = Depends(permit("customer_count.read")),
                               bbox: str | None = None, limit: int = Query(1000, ge=1, le=5000),
                               after: str | None = None):
    """Customers per circuit or transformer, as GeoJSON points on the asset, each with its source and the
    date of the count. Assets with no position are left out."""
    box = parse_bbox(bbox)
    sql = """SELECT a.id, a.asset_type, a.name, cc.customers, cc.as_of, cc.source,
                    ST_AsGeoJSON(ST_PointOnSurface(a.geom::geometry), 7)::jsonb AS geometry
             FROM app.customer_count cc JOIN app.asset a ON a.id = cc.asset_id
             WHERE a.geom IS NOT NULL AND a.retired_at IS NULL"""
    args: dict = {"limit": limit}
    if box:
        sql += " AND ST_Intersects(a.geom, ST_MakeEnvelope(%(x1)s, %(y1)s, %(x2)s, %(y2)s, 4326)::geography)"
        args |= dict(zip(("x1", "y1", "x2", "y2"), box, strict=True))
    if after:
        sql += " AND a.id > %(after)s"
        args["after"] = after
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(sql + " ORDER BY a.id LIMIT %(limit)s", args)).fetchall()
    return {"type": "FeatureCollection",
            "features": [{"type": "Feature", "id": r["id"], "geometry": r["geometry"], "properties": {
                "asset_id": r["id"], "asset_type": r["asset_type"], "name": r["name"], "customers": r["customers"],
                "as_of": r["as_of"].isoformat(), "source": r["source"]}} for r in rows],
            "next": rows[-1]["id"] if len(rows) == limit else None}


# ---- catalogue -------------------------------------------------------------------------------------------------


def _sources(rows) -> list[dict]:
    return [{"source": r["source"], "as_of": _iso(r["as_of"]), "count": r["n"]} for r in rows]


@router.get("/layers", operation_id="listLayers")
async def list_layers(request: Request, p: Principal = Depends(permit("layer.read"))):
    """What the caller's map may show. Each layer: id, title, group, where to fetch it, how many features
    the caller would get, and its sources with the newest date each (`as_of`)."""
    can = lambda action: allows(p.roles, action)  # noqa: E731
    out: list[dict] = []
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        async def q(sql, args=()):
            return await (await conn.execute(sql, args)).fetchall()

        if can("asset.read"):
            src = await q("""SELECT source, max(updated_at) AS as_of, count(*)::int AS n FROM app.asset
                             WHERE retired_at IS NULL GROUP BY source ORDER BY source""")
            out.append({"id": "assets", "title": "Assets", "group": "reference", "href": "/api/v1/assets",
                        "count": sum(r["n"] for r in src), "sources": _sources(src)})
        if can("critical_load.read"):
            src = await q("""SELECT category, source, max(source_date) AS as_of, count(*)::int AS n
                             FROM app.critical_load GROUP BY category, source ORDER BY category, source""")
            prisons = [r for r in src if r["category"] == "prison"]
            out.append({"id": "critical_loads", "title": "Critical loads", "group": "reference",
                        "href": "/api/v1/critical-loads", "count": sum(r["n"] for r in src),
                        "categories": sorted({r["category"] for r in src}), "sources": _sources(src)})
            out.append({"id": "prisons", "title": "Prisons", "group": "reference",
                        "href": "/api/v1/critical-loads?category=prison", "count": sum(r["n"] for r in prisons),
                        "sources": _sources(prisons)})
        if can("customer_count.read"):
            src = await q("""SELECT cc.source, max(cc.as_of) AS as_of, count(*)::int AS n
                             FROM app.customer_count cc JOIN app.asset a ON a.id = cc.asset_id
                             WHERE a.geom IS NOT NULL AND a.retired_at IS NULL GROUP BY cc.source ORDER BY 1""")
            out.append({"id": "customer_counts", "title": "Customer counts", "group": "reference",
                        "href": "/api/v1/customer-counts", "count": sum(r["n"] for r in src),
                        "sources": _sources(src)})
        if can("crew_alert.read"):
            rows = {r["alert_type"]: r for r in await q(
                """SELECT alert_type, count(*)::int AS n, max(created_at) AS as_of FROM app.crew_alert
                   WHERE cleared_at IS NULL AND expires_at > now() GROUP BY alert_type""")}
            for kind, title in (("roadblock", "Roadblocks"), ("flooding", "Flooding")):
                r = rows.get(kind)
                out.append({"id": f"{kind}s" if kind == "roadblock" else kind, "title": title, "group": "field",
                            "href": f"/api/v1/crew-alerts?alert_type={kind}", "count": r["n"] if r else 0,
                            "sources": [{"source": "crew_alerts", "as_of": _iso(r["as_of"]), "count": r["n"]}]
                            if r else []})
        if can("weather.read"):
            for r in await q(f"""SELECT {LAYER_COLS} FROM app.weather_layer WHERE retired_at IS NULL
                                 ORDER BY issued_at DESC, id LIMIT 100"""):
                out.append({"id": r["id"], "title": r["name"], "group": "weather", "kind": r["kind"],
                            "href": f"/api/v1/weather-layers/{r['id']}", "count": r["feature_count"],
                            "sources": [{"source": r["source"], "as_of": _iso(r["issued_at"]),
                                         "count": r["feature_count"]}],
                            "valid_from": _iso(r["valid_from"]), "valid_to": _iso(r["valid_to"]),
                            "storm_event_id": r["storm_event_id"]})
        # Public customer estimate and outage history (T7.33): public data, any reader of layers.
        out += await publicdata.catalogue(conn)
    # Aerial imagery (T7.31): files on the appliance's disk, not rows; anyone who may read layers sees them.
    # `count` is the archive's tile count.
    for m in imagery.catalogue(request.app.state.settings.imagery_dir):
        out.append({"id": m["id"], "title": m["title"], "group": "imagery", "kind": "raster",
                    "href": m["href"], "count": m["tiles"],
                    "sources": [{"source": m["method"] or "import", "as_of": m["captured"], "count": m["tiles"]}],
                    "attribution": m["attribution"], "captured": m["captured"], "captured_from": m["captured_from"],
                    "bounds": m["bounds"], "minzoom": m["minzoom"], "maxzoom": m["maxzoom"],
                    "tile_type": m["tile_type"]})
    return {"layers": out}
