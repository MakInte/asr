"""OGC API Features, read-only (plan 5.2, SRV-RPT-4), so GIS staff can add Birdseye layers to ArcGIS Pro or
ArcGIS Enterprise on the utility's own network.

Part 1 (Core) with GeoJSON, nothing else: no CRS other than CRS84, no filtering beyond `bbox`, `datetime`
and `limit`/`offset`, plus `storm_event_id`.

* Collections are the export layers (`exports.EXPORT_LAYERS`), with the same rules: rows by RLS, a
  collection only for a role that may read it, columns some roles may not see left out for them, and
  exercise storm events left out unless `storm_event_id` names one.
* Credential: a GIS key (giskeys.py; HTTP Basic or Bearer), or a normal token with scope `read`.
* `datetime` narrows layers that have a time (faults, patrol zones: when filed or made) and is ignored
  for the others, as the standard asks. An interval's ends are inclusive.
* Every items or item request is audited (`export.ogc`), with the credential it used.

Links are absolute, from `FV_PUBLIC_URL` when set (behind a proxy), else the URL this process saw.
"""

from __future__ import annotations

from datetime import datetime, timedelta, timezone
from typing import Annotated, Any
from urllib.parse import urlencode

from fastapi import APIRouter, Depends, Path, Query, Request
from fastapi.responses import JSONResponse

from . import audit
from .access import allows, permit
from .db import Principal
from .exports import EXPORT_LAYERS, ExportLayer, Filters, check_filters, conditions, fetch, parse_bbox, visible_cols
from .geoformats import feature_json
from .giskeys import gis_or_token
from .problems import ApiError, not_found
from .summaries import STM

router = APIRouter(tags=["gis"])

CRS84 = "http://www.opengis.net/def/crs/OGC/1.3/CRS84"
GREGORIAN = "http://www.opengis.net/def/uom/ISO-8601/0/Gregorian"
CONFORMANCE = ["http://www.opengis.net/spec/ogcapi-features-1/1.0/conf/core",
               "http://www.opengis.net/spec/ogcapi-features-1/1.0/conf/geojson"]
JSON, GEOJSON = "application/json", "application/geo+json"
DEFAULT_LIMIT, MAX_LIMIT = 100, 10_000
FEATURE_ID = r"^[A-Za-z0-9_-]{1,64}$"
TICK = timedelta(microseconds=1)

caller = permit("export.read", base=gis_or_token())


def root(request: Request) -> str:
    """The absolute URL of `/ogc`."""
    path = request.url.path
    path = path[: path.index("/ogc") + len("/ogc")]
    public: str | None = request.app.state.settings.public_url
    return (public.rstrip("/") if public else str(request.base_url).rstrip("/")) + path


def link(href: str, rel: str, type_: str, title: str | None = None) -> dict[str, str]:
    out = {"href": href, "rel": rel, "type": type_}
    if title:
        out["title"] = title
    return out


def check_f(f: str | None, *allowed: str) -> None:
    if f is not None and f not in allowed:
        raise ApiError(400, "invalid_request", f"f must be one of {', '.join(allowed)}")


def parse_datetime(raw: str | None) -> tuple[datetime | None, datetime | None]:
    """An RFC 3339 instant or interval (`a/b`, `../b`, `a/..`) → [start, end), the end made exclusive."""
    if raw is None:
        return None, None

    def one(s: str) -> datetime | None:
        if s in ("", ".."):
            return None
        try:
            t = datetime.fromisoformat(s)
        except ValueError:
            raise ApiError(400, "invalid_request", f"datetime: {s!r} is not RFC 3339") from None
        if t.tzinfo is None:
            raise ApiError(400, "invalid_request", "datetime needs a time zone, such as Z")
        return t

    if "/" not in raw:
        t = one(raw)
        if t is None:
            raise ApiError(400, "invalid_request", "datetime is an instant or an interval")
        return t, t + TICK
    a, _, b = raw.partition("/")
    start, end = one(a), one(b)
    if start is None and end is None:
        raise ApiError(400, "invalid_request", "datetime: an interval needs at least one end")
    if start and end and end < start:
        raise ApiError(400, "invalid_request", "datetime: the interval ends before it begins")
    return start, end + TICK if end else None


def readable(p: Principal, request: Request) -> dict[str, ExportLayer]:
    wf = request.state.access.work_functions
    return {cid: spec for cid, spec in EXPORT_LAYERS.items() if allows(p.roles, spec.action, wf)}


def layer(p: Principal, request: Request, cid: str) -> ExportLayer:
    spec = EXPORT_LAYERS.get(cid)
    if spec is None:
        raise not_found("no such collection")
    if not allows(p.roles, spec.action, request.state.access.work_functions):
        raise ApiError(403, "forbidden", f"your role can't read {cid}")
    return spec


async def collection(conn, request: Request, cid: str, spec: ExportLayer) -> dict[str, Any]:
    where, prm = conditions(spec, Filters())    # the extent of what an unfiltered request returns
    tmin = f"min({spec.time})" if spec.time else "NULL::timestamptz"
    tmax = f"max({spec.time})" if spec.time else "NULL::timestamptz"
    ext = await (await conn.execute(
        f"""SELECT ST_XMin(e) AS x0, ST_YMin(e) AS y0, ST_XMax(e) AS x1, ST_YMax(e) AS y1, tmin, tmax
            FROM (SELECT ST_Extent({spec.geom}::geometry) AS e, {tmin} AS tmin, {tmax} AS tmax
                  {spec.source}{where}) s""", prm)).fetchone()
    bbox = [ext["x0"], ext["y0"], ext["x1"], ext["y1"]] if ext["x0"] is not None else [-180, -90, 180, 90]
    extent: dict[str, Any] = {"spatial": {"bbox": [[round(v, 7) for v in bbox]], "crs": CRS84}}
    if spec.time:
        extent["temporal"] = {"interval": [[_iso(ext["tmin"]), _iso(ext["tmax"])]], "trs": GREGORIAN}
    base = f"{root(request)}/collections/{cid}"
    return {"id": cid, "title": spec.title, "itemType": "feature", "crs": [CRS84], "extent": extent,
            "links": [link(base, "self", JSON, "This collection"),
                      link(f"{base}/items", "items", GEOJSON, f"{spec.title} as GeoJSON")]}


def _iso(t: datetime | None) -> str | None:
    return t.astimezone(timezone.utc).isoformat().replace("+00:00", "Z") if t else None


@router.get("/ogc", operation_id="getOgcLanding")
async def landing(request: Request, p: Principal = Depends(caller), f: str | None = None):
    check_f(f, "json")
    r = root(request)
    return JSONResponse({
        "title": "Birdseye", "description": "Birdseye layers for GIS: faults, assets, critical loads, patrol zones",
        "links": [link(r, "self", JSON, "This document"),
                  link(f"{r}/conformance", "conformance", JSON, "Conformance classes"),
                  link(f"{r}/collections", "data", JSON, "Collections")]})


@router.get("/ogc/conformance", operation_id="getOgcConformance")
async def conformance(p: Principal = Depends(caller), f: str | None = None):
    check_f(f, "json")
    return JSONResponse({"conformsTo": CONFORMANCE})


@router.get("/ogc/collections", operation_id="listOgcCollections")
async def collections(request: Request, p: Principal = Depends(caller), f: str | None = None):
    check_f(f, "json")
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        out = [await collection(conn, request, cid, spec) for cid, spec in readable(p, request).items()]
    r = root(request)
    return JSONResponse({"links": [link(f"{r}/collections", "self", JSON, "Collections")], "collections": out})


@router.get("/ogc/collections/{collection_id}", operation_id="getOgcCollection")
async def get_collection(request: Request, collection_id: Annotated[str, Path(max_length=64)],
                         p: Principal = Depends(caller), f: str | None = None):
    check_f(f, "json")
    spec = layer(p, request, collection_id)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        return JSONResponse(await collection(conn, request, collection_id, spec))


async def _audit(conn, p: Principal, request: Request, cid: str, detail: dict[str, Any]) -> None:
    await audit.record(conn, p.org_id, str(p.user_id), "export.ogc", cid,
                       {**detail, "credential": "gis_key" if p.gis_key_id else "token", "gis_key_id": p.gis_key_id},
                       request.state.request_id)


@router.get("/ogc/collections/{collection_id}/items", operation_id="getOgcItems")
async def items(request: Request, collection_id: Annotated[str, Path(max_length=64)],
                p: Principal = Depends(caller),
                limit: Annotated[int, Query(ge=1, le=MAX_LIMIT)] = DEFAULT_LIMIT,
                offset: Annotated[int, Query(ge=0)] = 0,
                bbox: str | None = None,
                datetime_: Annotated[str | None, Query(alias="datetime", max_length=80)] = None,
                storm_event_id: Annotated[str | None, Query(pattern=STM)] = None, f: str | None = None):
    check_f(f, "json", "geojson")
    spec = layer(p, request, collection_id)
    cols = visible_cols(spec, p, request.state.access.work_functions)
    start, end = parse_datetime(datetime_)
    filters = Filters(storm_event_id, start if spec.time else None, end if spec.time else None, parse_bbox(bbox))
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        await check_filters(conn, spec, filters)
        rows = await fetch(conn, spec, cols, filters, limit, offset)
        where, prm = conditions(spec, filters)
        matched = (await (await conn.execute(f"SELECT count(*) AS n {spec.source}{where}", prm)).fetchone())["n"]
        now = (await (await conn.execute("SELECT now() AS t")).fetchone())["t"]
        await _audit(conn, p, request, collection_id,
                     {"rows": len(rows), "offset": offset, "limit": limit, "bbox": bbox, "datetime": datetime_,
                      "storm_event_id": storm_event_id, "columns": [c.field.name for c in cols]})
    base = f"{root(request)}/collections/{collection_id}"
    query = {k: v for k, v in request.query_params.items() if k not in ("offset", "limit")}

    def page(at: int) -> str:
        return f"{base}/items?" + urlencode({**query, "limit": limit, "offset": at})

    links = [link(page(offset), "self", GEOJSON, "This page"), link(base, "collection", JSON, spec.title)]
    if offset + len(rows) < matched:
        links.append(link(page(offset + limit), "next", GEOJSON, "Next page"))
    if offset > 0:
        links.append(link(page(max(0, offset - limit)), "prev", GEOJSON, "Previous page"))
    fields = [c.field for c in cols]
    return JSONResponse({"type": "FeatureCollection", "numberMatched": matched, "numberReturned": len(rows),
                         "timeStamp": _iso(now), "links": links,
                         "features": [feature_json(fields, r) for r in rows]},
                        media_type=GEOJSON, headers={"Cache-Control": "private, no-store"})


@router.get("/ogc/collections/{collection_id}/items/{feature_id}", operation_id="getOgcItem")
async def item(request: Request, collection_id: Annotated[str, Path(max_length=64)],
               feature_id: Annotated[str, Path(pattern=FEATURE_ID)], p: Principal = Depends(caller),
               f: str | None = None):
    check_f(f, "json", "geojson")
    spec = layer(p, request, collection_id)
    cols = visible_cols(spec, p, request.state.access.work_functions)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await fetch(conn, spec, cols, Filters(fid=feature_id), 1)
        if not rows:
            raise not_found("no such feature")
        await _audit(conn, p, request, collection_id, {"rows": 1, "feature_id": feature_id})
    base = f"{root(request)}/collections/{collection_id}"
    out = feature_json([c.field for c in cols], rows[0])
    out["links"] = [link(f"{base}/items/{feature_id}", "self", GEOJSON, "This feature"),
                    link(base, "collection", JSON, spec.title)]
    return JSONResponse(out, media_type=GEOJSON, headers={"Cache-Control": "private, no-store"})
