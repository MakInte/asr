"""The asset register (plan phase 1.2–1.4, SRV-DM-3/4/5): hierarchy queries and the read API.

Assets form a tree through `parent_id`: substation → circuit → span → pole or equipment. A fault names
the asset it is on (`hazard_flag.asset_id`), so "every open fault on a circuit" is every open fault on the
circuit or anything below it.

Every asset says where it came from (`source`): the utility's GIS export, the OSM seed (`osm`, which must
be credited to OpenStreetMap: `attribution`) or entered by hand. `GET /assets/coverage` shows how much of
the register each source supplies, so a dashboard can label OSM assets and show how much is still OSM.
"""

from __future__ import annotations

import re

from fastapi import APIRouter, Depends, Query, Request

from .access import permit
from .db import Principal
from .problems import ApiError, not_found

# Not yet closed out: `remediated` still waits for someone to verify it.
OPEN_STATUSES = ["reported", "assigned", "in_progress", "remediated"]

OPEN_FAULTS_UNDER_SQL = """
SELECT f.id, f.hazard_type, f.severity, f.status, f.asset_id, s.depth
FROM app.asset_subtree(%s) s
JOIN app.hazard_flag f ON f.org_id = (SELECT app.current_org()) AND f.asset_id = s.id
WHERE f.status = ANY (%s)
ORDER BY s.depth, f.created_at, f.id"""

ATTRIBUTION = {"osm": "© OpenStreetMap contributors, ODbL 1.0"}
ASSET_ID = re.compile(r"^ast_[0-9a-f]{32}$")


async def open_faults_under(conn, asset_id: str) -> list[dict]:
    """Open faults on `asset_id` or any asset below it, nearest first. Needs the caller's org context."""
    cur = await conn.execute(OPEN_FAULTS_UNDER_SQL, (asset_id, OPEN_STATUSES))
    return list(await cur.fetchall())


router = APIRouter(tags=["assets"])

COLUMNS = """a.id, a.source, a.external_id, a.asset_type, a.name, a.parent_id, a.attributes, a.retired_at,
             a.updated_at, ST_AsGeoJSON(a.geom, 7)::jsonb AS geometry"""


def feature(row: dict) -> dict:
    return {"type": "Feature", "id": row["id"], "geometry": row["geometry"], "properties": {
        "source": row["source"], "external_id": row["external_id"], "asset_type": row["asset_type"],
        "name": row["name"], "parent_id": row["parent_id"], "attributes": row["attributes"],
        "retired": row["retired_at"] is not None, "updated_at": row["updated_at"],
        "attribution": ATTRIBUTION.get(row["source"])}}


def parse_bbox(bbox: str | None) -> tuple[float, float, float, float] | None:
    if bbox is None:
        return None
    try:
        x1, y1, x2, y2 = (float(v) for v in bbox.split(","))
    except ValueError:
        raise ApiError(400, "invalid_bbox", "bbox is min_lon,min_lat,max_lon,max_lat") from None
    if not (-180 <= x1 < x2 <= 180 and -90 <= y1 < y2 <= 90):
        raise ApiError(400, "invalid_bbox", "bbox is min_lon,min_lat,max_lon,max_lat, inside the globe")
    return x1, y1, x2, y2


@router.get("/assets", operation_id="listAssets")
async def list_assets(request: Request, p: Principal = Depends(permit("asset.read")),
                      bbox: str | None = None, asset_type: str | None = Query(None, alias="type"),
                      source: str | None = None, include_retired: bool = False,
                      limit: int = Query(1000, ge=1, le=5000), after: str | None = None):
    """Assets as a GeoJSON FeatureCollection, in id order; `next` is the `after` for the next page."""
    box = parse_bbox(bbox)
    sql = f"SELECT {COLUMNS} FROM app.asset a WHERE a.org_id = %(org)s"
    args: dict = {"org": p.org_id, "limit": limit}
    if box:
        sql += " AND ST_Intersects(a.geom, ST_MakeEnvelope(%(x1)s, %(y1)s, %(x2)s, %(y2)s, 4326)::geography)"
        args |= dict(zip(("x1", "y1", "x2", "y2"), box, strict=True))
    if asset_type:
        sql += " AND a.asset_type = %(type)s"
        args["type"] = asset_type
    if source:
        sql += " AND a.source = %(source)s"
        args["source"] = source
    if not include_retired:
        sql += " AND a.retired_at IS NULL"
    if after:
        sql += " AND a.id > %(after)s"
        args["after"] = after
    sql += " ORDER BY a.id LIMIT %(limit)s"
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(sql, args)).fetchall()
    features = [feature(r) for r in rows]
    return {"type": "FeatureCollection", "features": features,
            "next": rows[-1]["id"] if len(rows) == limit else None,
            "attributions": sorted({f["properties"]["attribution"] for f in features} - {None})}


@router.get("/assets/coverage", operation_id="getAssetCoverage")
async def coverage(request: Request, p: Principal = Depends(permit("asset.read"))):
    """How much of the register each source supplies: counts by type, the area covered, the last change."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            """SELECT source, asset_type, count(*) AS n, max(updated_at) AS updated_at,
                      ST_XMin(ST_Extent(geom::geometry)) AS x1, ST_YMin(ST_Extent(geom::geometry)) AS y1,
                      ST_XMax(ST_Extent(geom::geometry)) AS x2, ST_YMax(ST_Extent(geom::geometry)) AS y2
               FROM app.asset WHERE org_id = %s AND retired_at IS NULL
               GROUP BY source, asset_type ORDER BY source, asset_type""", (p.org_id,))).fetchall()
    out: dict[str, dict] = {}
    for r in rows:
        s = out.setdefault(r["source"], {"source": r["source"], "assets": 0, "by_type": {}, "bbox": None,
                                         "updated_at": None, "attribution": ATTRIBUTION.get(r["source"])})
        s["assets"] += r["n"]
        s["by_type"][r["asset_type"]] = r["n"]
        s["updated_at"] = max(filter(None, (s["updated_at"], r["updated_at"])))
        if r["x1"] is not None:
            b = s["bbox"] or [r["x1"], r["y1"], r["x2"], r["y2"]]
            s["bbox"] = [min(b[0], r["x1"]), min(b[1], r["y1"]), max(b[2], r["x2"]), max(b[3], r["y2"])]
    total = sum(s["assets"] for s in out.values())
    for s in out.values():
        s["share"] = round(s["assets"] / total, 4) if total else 0
    return {"assets": total, "sources": list(out.values())}


async def _asset(conn, p: Principal, asset_id: str) -> dict:
    if not ASSET_ID.match(asset_id):
        raise not_found()
    row = await (await conn.execute(f"SELECT {COLUMNS} FROM app.asset a WHERE a.org_id = %s AND a.id = %s",
                                    (p.org_id, asset_id))).fetchone()
    if row is None:
        raise not_found()
    return row


@router.get("/assets/{asset_id}", operation_id="getAsset")
async def get_asset(asset_id: str, request: Request, p: Principal = Depends(permit("asset.read"))):
    """One asset, its parent and how many assets sit directly under it."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await _asset(conn, p, asset_id)
        parent = None
        if row["parent_id"]:
            parent = await (await conn.execute(
                "SELECT id, external_id, asset_type, name FROM app.asset WHERE org_id = %s AND id = %s",
                (p.org_id, row["parent_id"]))).fetchone()
        children = await (await conn.execute(
            "SELECT count(*) AS n FROM app.asset WHERE org_id = %s AND parent_id = %s AND retired_at IS NULL",
            (p.org_id, asset_id))).fetchone()
        customers = await (await conn.execute(
            "SELECT customers AS count, as_of, source FROM app.customer_count WHERE org_id = %s AND asset_id = %s",
            (p.org_id, asset_id))).fetchone()
        below = await (await conn.execute(
            """SELECT sum(c.customers) AS n FROM app.asset_subtree(%s) s
               JOIN app.customer_count c ON c.org_id = %s AND c.asset_id = s.id WHERE s.depth > 0""",
            (asset_id, p.org_id))).fetchone()
    return {**feature(row), "parent": parent, "children": children["n"], "customers": customers,
            "customers_below": below["n"]}


@router.get("/assets/{asset_id}/faults", operation_id="listAssetFaults")
async def asset_faults(asset_id: str, request: Request, p: Principal = Depends(permit("fault.read"))):
    """Open faults on this asset or anything below it (a circuit: its spans, poles and equipment)."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        await _asset(conn, p, asset_id)
        rows = await open_faults_under(conn, asset_id)
    return {"faults": rows}


# ---- critical loads (plan 1.5) ------------------------------------------------------------------------------

@router.get("/critical-loads", operation_id="listCriticalLoads")
async def list_critical_loads(request: Request, p: Principal = Depends(permit("critical_load.read")),
                              bbox: str | None = None, category: str | None = None,
                              limit: int = Query(1000, ge=1, le=5000), after: str | None = None):
    """Hospitals, water plants, emergency services and the utility's critical customers, as GeoJSON, each
    with its source and date (and the pack it came in). Residential critical-care rows (`restricted`) are
    returned only to supervisors, admins and auditors: the database never shows them to anyone else."""
    box = parse_bbox(bbox)
    sql = """SELECT c.id, c.category, c.name, c.restricted, c.source, c.source_date, c.asset_id,
                    ST_AsGeoJSON(c.geom, 7)::jsonb AS geometry, i.pack
             FROM app.critical_load c
             LEFT JOIN app.data_import i ON i.org_id = c.org_id AND i.id = c.import_id
             WHERE c.org_id = %(org)s"""
    args: dict = {"org": p.org_id, "limit": limit}
    if box:
        sql += " AND ST_Intersects(c.geom, ST_MakeEnvelope(%(x1)s, %(y1)s, %(x2)s, %(y2)s, 4326)::geography)"
        args |= dict(zip(("x1", "y1", "x2", "y2"), box, strict=True))
    if category:
        sql += " AND c.category = %(category)s"
        args["category"] = category
    if after:
        sql += " AND c.id > %(after)s"
        args["after"] = after
    sql += " ORDER BY c.id LIMIT %(limit)s"
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(sql, args)).fetchall()
    features = [{"type": "Feature", "id": r["id"], "geometry": r["geometry"], "properties": {
        "category": r["category"], "name": r["name"], "restricted": r["restricted"], "source": r["source"],
        "source_date": r["source_date"], "asset_id": r["asset_id"],
        "pack": None if r["pack"] is None else {k: r["pack"].get(k) for k in
                                                 ("pack", "version", "title", "source", "licence")}}}
        for r in rows]
    return {"type": "FeatureCollection", "features": features, "next": rows[-1]["id"] if len(rows) == limit else None}
