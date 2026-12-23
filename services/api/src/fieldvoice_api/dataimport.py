"""File imports from utility exports (plan phase 1.3, SRV-DM-3, T6.26; migration 0021).

The utility's GIS staff export their asset register as GeoJSON, CSV (lat/lon or WKT columns), a zipped
Shapefile, a zipped File Geodatabase or a GeoPackage; an admin uploads it with a column mapping. Nothing
here reaches a live GIS server: the file is the only link (plan §1 B).

    1. `POST /data-imports` describes the import (kind, source, format, mapping, dry run or not);
    2. `PUT /data-imports/{id}/file` uploads the file, which queues `fv:data_import` on the `import` class;
    3. `GET /data-imports/{id}` gives its status, counts and the rows refused and why.

`fieldvoice-admin import-assets` does the same from the command line, inline.

Rows are upserted on `(source, external_id)`. A row whose values all match what is stored is left alone,
so importing the same file again changes nothing. A full load (`full`) also retires assets of that source
the file no longer lists. A dry run does all the work in a savepoint and rolls it back.

Files are read with pyogrio, whose wheels bundle GDAL (GeoJSON, Shapefile, OpenFileGDB, GPKG drivers);
only local paths are opened, never a URL, and PostGIS does any reprojection, so nothing is downloaded.
"""

from __future__ import annotations

import csv
import hashlib
import io
import json
import logging
import math
import os
import re
import tempfile
import zipfile
from collections.abc import Iterator
from dataclasses import dataclass, field
from datetime import date, datetime
from pathlib import Path
from typing import Any, Literal

from fastapi import APIRouter, Depends, Request
from pydantic import BaseModel, ConfigDict, Field

from . import audit, jobqueue
from .access import permit
from .db import Principal
from .problems import ApiError, not_found

log = logging.getLogger(__name__)

os.environ.setdefault("PROJ_NETWORK", "OFF")          # never fetch PROJ grids
os.environ.setdefault("GDAL_HTTP_TIMEOUT", "1")
os.environ.setdefault("CPL_VSIL_CURL_ALLOWED_EXTENSIONS", ".none")

Kind = Literal["assets", "customer_counts", "critical_loads",
               # Rscribe T7.33: public files with fixed layouts (publicdata.py)
               "census_counties", "census_blocks", "eia861", "eaglei_outages", "eaglei_customers"]
Format = Literal["geojson", "csv", "shapefile", "filegdb", "gpkg", "osm", "datapack", "eia861"]
CODE = re.compile(r"^[a-z][a-z0-9_]{0,47}$")
MAX_REJECTS = 200


class MappingError(ValueError):
    """The mapping or the file can't be used at all (as opposed to one bad row, which is a reject)."""


# ---- reading -----------------------------------------------------------------------------------------------

def detect_format(filename: str) -> str:
    name = filename.lower()
    if name.endswith((".geojson", ".json")):
        return "geojson"
    if name.endswith((".csv", ".csv.gz")):
        return "csv"
    if name.endswith(".gpkg"):
        return "gpkg"
    if name.endswith((".osm.pbf", ".pbf", ".osm")):
        return "osm"
    if name.endswith(".fvpack.zip"):
        return "datapack"
    if re.match(r"f861\d{4}", Path(name).name):
        return "eia861"
    if name.endswith((".gdb", ".gdb.zip")):
        return "filegdb"
    if name.endswith((".shp", ".zip")):
        return "shapefile"
    raise MappingError(f"can't tell the format of {filename!r}: name it .geojson, .csv, .zip, .gdb.zip, .gpkg, .osm.pbf or .fvpack.zip")


def _gdal_path(path: Path, fmt: str) -> str:
    """A local path GDAL can open; a zip is read in place through /vsizip/."""
    if not path.exists():
        raise MappingError(f"no such file: {path}")
    if path.is_file() and zipfile.is_zipfile(path):
        with zipfile.ZipFile(path) as z:
            names = z.namelist()
        if fmt == "filegdb":
            gdbs = sorted({n.split(".gdb/")[0] + ".gdb" for n in names if ".gdb/" in n})
            if len(gdbs) != 1:
                raise MappingError("the zip must hold exactly one .gdb folder")
            return f"/vsizip/{path}/{gdbs[0]}"
        shps = [n for n in names if n.lower().endswith(".shp")]
        if len(shps) != 1:
            raise MappingError("the zip must hold exactly one .shp (with its .shx, .dbf and .prj)")
        return f"/vsizip/{path}/{shps[0]}"
    return str(path)


def _plain(v: Any) -> Any:
    """A value from GDAL as JSON: numpy scalars to Python, NaN to None, dates to ISO 8601."""
    if v is None:
        return None
    if hasattr(v, "item"):
        v = v.item()
    if isinstance(v, float) and math.isnan(v):
        return None
    if isinstance(v, (datetime, date)):
        return v.isoformat()
    if isinstance(v, bytes):
        return None
    return v


@dataclass
class Raw:
    n: int                              # 1-based row number in the file
    fields: dict[str, Any]
    wkb: bytes | None = None
    wkt: str | None = None
    srid: int = 4326
    reason: str | None = None           # refused while reading


def _srid(crs: str | None, default: int | None) -> int:
    if not crs:
        if default is None:
            raise MappingError("the file has no coordinate system: export it with one, or give `srid`")
        return default
    m = re.fullmatch(r"(?:EPSG|epsg):(\d+)", crs.strip())
    if not m:
        raise MappingError(f"coordinate system {crs!r} has no EPSG code: export in EPSG:4326 or give `srid`")
    return int(m.group(1))


def read_gdal(path: Path, fmt: str, layer: str | None = None, srid: int | None = None) -> Iterator[Raw]:
    import pyogrio
    from pyogrio import raw

    gpath = _gdal_path(path, fmt)
    layers = [str(row[0]) for row in pyogrio.list_layers(gpath)]
    if layer is None and len(layers) > 1:
        raise MappingError(f"the file has {len(layers)} layers; name one in `layer`: {', '.join(layers)}")
    if layer is not None and layer not in layers:
        raise MappingError(f"no layer {layer!r}; the file has: {', '.join(layers)}")
    meta, _fids, geoms, values = raw.read(gpath, layer=layer)
    default = 4326 if fmt == "geojson" else srid
    epsg = srid if srid is not None else _srid(meta.get("crs"), default)
    names = [str(n) for n in meta["fields"]]
    for i in range(len(geoms) if geoms is not None else len(values[0]) if values else 0):
        rec = {name: _plain(values[j][i]) for j, name in enumerate(names)}
        g = geoms[i] if geoms is not None else None
        yield Raw(i + 1, rec, wkb=bytes(g) if g is not None else None, srid=epsg)


def read_csv(path: Path, lat: str | None, lon: str | None, wkt: str | None, srid: int | None) -> Iterator[Raw]:
    text = path.read_bytes().decode("utf-8-sig")
    reader = csv.DictReader(io.StringIO(text, newline=""))
    cols = reader.fieldnames or []
    for col in (lat, lon, wkt):
        if col is not None and col not in cols:
            raise MappingError(f"no column {col!r}; the file has: {', '.join(cols)}")
    for i, rec in enumerate(reader, start=1):
        rec = {k: (v if v != "" else None) for k, v in rec.items() if k is not None}
        r = Raw(i, rec, srid=srid or 4326)
        if wkt is not None:
            r.wkt = rec.get(wkt)
        elif lat is not None and lon is not None and (rec.get(lat) or rec.get(lon)):
            try:
                y, x = float(rec[lat]), float(rec[lon])
            except (TypeError, ValueError):
                r.reason = "latitude or longitude is not a number"
            else:
                if srid in (None, 4326) and not (-90 <= y <= 90 and -180 <= x <= 180):
                    r.reason = "latitude or longitude out of range"
                else:
                    r.wkt = f"POINT({x!r} {y!r})"
        yield r


# ---- the OSM seed (plan 1.4, SRV-DM-4) ---------------------------------------------------------------------

#: OSM `power=*` values that are grid assets, kept with the same name. Generators and plants (rooftop solar
#: is most of them) are not.
OSM_POWER = ("pole", "tower", "portal", "line", "minor_line", "cable", "substation", "transformer", "switch",
             "busbar", "bay", "compensator", "converter", "terminal", "insulator", "switchgear")
OSM_LAYERS = {"points": "node", "lines": "way", "multilinestrings": "relation", "multipolygons": None}
OSM_CONFIG = Path(__file__).with_name("osmconf-power.ini")
OSM_ATTRIBUTION = "© OpenStreetMap contributors, ODbL 1.0"
OSM_MAPPING = {"external_id": "osm_id", "asset_type": "power", "name": "name"}


def read_osm(path: Path) -> Iterator[Raw]:
    """Power features from an offline OSM extract (`.osm.pbf` or `.osm`), as rows with an `osm_id` of
    `node/1`, `way/2` or `relation/3` and the tags `osmconf-power.ini` keeps."""
    import pyogrio
    from pyogrio import raw

    if not path.is_file():
        raise MappingError(f"no such file: {path}")
    pyogrio.set_gdal_config_options({"OSM_CONFIG_FILE": str(OSM_CONFIG)})
    where = "power IN (" + ", ".join(f"'{v}'" for v in OSM_POWER) + ")"
    n = 0
    for layer, kind in OSM_LAYERS.items():
        meta, _fids, geoms, values = raw.read(str(path), layer=layer, where=where)
        names = [str(f) for f in meta["fields"]]
        for i in range(len(geoms)):
            rec = {name: _plain(values[j][i]) for j, name in enumerate(names)}
            way = rec.pop("osm_way_id", None)
            oid = rec.pop("osm_id", None)
            rec["osm_id"] = f"way/{way}" if way else f"{kind or 'relation'}/{oid}" if oid else None
            n += 1
            yield Raw(n, rec, wkb=bytes(geoms[i]) if geoms[i] is not None else None, srid=4326)


def read_file(path: Path, fmt: str, m: Mapping) -> Iterator[Raw]:
    if fmt == "osm":
        return read_osm(path)
    if fmt == "csv":
        return read_csv(path, m.lat, m.lon, m.wkt, m.srid)
    return read_gdal(path, fmt, m.layer, m.srid)


# ---- mapping -----------------------------------------------------------------------------------------------

class Mapping(BaseModel):
    """Which source columns feed which fields. Columns not mapped go to `attributes` (or only those named)."""

    model_config = ConfigDict(extra="forbid")
    external_id: str | None = Field(None, description="column with the utility's id for the row (required, "
                                                      "except for the public kinds, whose files fix it)")
    # assets
    asset_type: str | None = Field(None, description="column with the asset type")
    asset_type_value: str | None = Field(None, description="one type for every row, when no column has it")
    type_map: dict[str, str] = Field(default_factory=dict, description="source type value → Rscribe type")
    name: str | None = None
    parent: str | None = Field(None, description="column with the parent asset's external id (same source)")
    attributes: list[str] | None = Field(None, description="columns to keep; None: every unmapped column")
    # geometry: CSV columns, or the GDAL layer and an override for files without an EPSG code
    lat: str | None = None
    lon: str | None = None
    wkt: str | None = None
    srid: int | None = Field(None, ge=1024, le=999999)
    layer: str | None = None
    # customer counts (external_id names the circuit or transformer) and critical loads
    customers: str | None = Field(None, description="column with the number of customers")
    as_of: str | None = Field(None, description="column with the date the count is from")
    as_of_value: date | None = Field(None, description="one date for every count")
    asset: str | None = Field(None, description="critical loads: column with the feeding asset's external id")
    asset_source: str = Field("gis", pattern=r"^[a-z][a-z0-9_]{0,31}$",
                              description="the source whose external ids those are")
    category: str | None = Field(None, description="critical loads: column with the category")
    category_value: str | None = None
    restricted: str | None = Field(None, description="critical loads: column, true for residential critical care")
    restricted_value: bool | None = None
    source_date: str | None = Field(None, description="critical loads: column with the date of the data")
    source_date_value: date | None = None
    # the public kinds (T7.33): keep only these states' rows, and the data year when the file name lacks it
    states: list[str] | None = Field(None, max_length=60, description="public kinds: USPS state codes to keep")
    year: int | None = Field(None, ge=1990, le=2100, description="public kinds: the data year")

    def check(self, kind: str, fmt: str) -> None:
        from . import publicdata

        if kind in publicdata.KINDS:
            source, formats, _id = publicdata.KINDS[kind]
            if fmt not in formats:
                raise MappingError(f"{kind} is read from a {' or '.join(formats)} file, not {fmt}")
            extra = set(self.model_dump(exclude_none=True, exclude_defaults=True)) - {"external_id", "states", "year"}
            if extra or self.external_id not in (None, _id):
                raise MappingError(f"{kind} has a fixed layout: the mapping may give only `states` and `year`")
            publicdata.state_prefixes(self.states)
            return
        if self.external_id is None:
            raise MappingError("give the external_id column")
        if self.states is not None or self.year is not None:
            raise MappingError("states and year are for the public kinds")
        if fmt == "osm" and self.model_dump(exclude_none=True, exclude_defaults=True) != OSM_MAPPING:
            raise MappingError("an OSM extract has a fixed mapping: leave `mapping` out")
        if fmt == "datapack":
            if kind != "critical_loads":
                raise MappingError("a data pack holds critical loads")
            return   # its mapping comes from the pack itself
        one_of = {"assets": [("asset_type", "asset_type_value")],
                  "customer_counts": [("as_of", "as_of_value")],
                  "critical_loads": [("category", "category_value"), ("source_date", "source_date_value")]}
        for col, value in one_of[kind]:
            if (getattr(self, col) is None) == (getattr(self, value) is None):
                raise MappingError(f"give exactly one of {col} (a column) and {value}")
        if kind == "customer_counts" and self.customers is None:
            raise MappingError("give the customers column")
        if kind == "critical_loads" and self.name is None:
            raise MappingError("give the name column")
        if kind != "customer_counts":
            if fmt == "csv" and self.wkt is None and (self.lat is None or self.lon is None):
                raise MappingError("a CSV needs lat and lon columns, or a wkt column")
        if fmt != "csv" and (self.lat or self.lon or self.wkt):
            raise MappingError("lat, lon and wkt are for CSV files; other formats carry their geometry")

    def used(self) -> set[str]:
        return {c for c in (self.external_id, self.asset_type, self.name, self.parent, self.lat, self.lon, self.wkt,
                            self.customers, self.as_of, self.asset, self.category, self.restricted, self.source_date)
                if c is not None}


def _asset_type(m: Mapping, rec: dict) -> str | None:
    raw = m.asset_type_value if m.asset_type is None else rec.get(m.asset_type)
    if raw is None:
        return None
    raw = str(raw).strip()
    t = m.type_map.get(raw, raw).strip().lower().replace(" ", "_").replace("-", "_")
    return t if CODE.match(t) else None


# ---- loading assets ----------------------------------------------------------------------------------------

@dataclass
class Result:
    counts: dict[str, int] = field(default_factory=dict)
    rejects: list[dict] = field(default_factory=list)

    def reject(self, n: int, external_id: Any, reason: str) -> None:
        self.counts["rejected"] = self.counts.get("rejected", 0) + 1
        if len(self.rejects) < MAX_REJECTS:
            self.rejects.append({"row": n, "external_id": None if external_id is None else str(external_id),
                                 "reason": reason})


STAGE_SQL = """
CREATE TEMP TABLE asset_stage (n int, external_id text, asset_type text, name text, parent_ext text,
  wkt text, wkb bytea, srid int, attributes jsonb, geom geography) ON COMMIT DROP"""

UPSERT_SQL = """
WITH up AS (
  INSERT INTO app.asset AS a (org_id, source, external_id, asset_type, name, geom, attributes, import_id)
  SELECT %(org)s, %(source)s, external_id, asset_type, name, geom, attributes, %(imp)s FROM asset_stage
  ON CONFLICT (org_id, source, external_id) DO UPDATE
    SET asset_type = EXCLUDED.asset_type, name = EXCLUDED.name, geom = EXCLUDED.geom,
        attributes = EXCLUDED.attributes, import_id = EXCLUDED.import_id, retired_at = NULL, updated_at = now()
    WHERE (a.asset_type, a.name, a.attributes, ST_AsEWKB(a.geom::geometry), a.retired_at IS NULL)
          IS DISTINCT FROM (EXCLUDED.asset_type, EXCLUDED.name, EXCLUDED.attributes, ST_AsEWKB(EXCLUDED.geom::geometry), true)
  RETURNING (xmax = 0) AS inserted)
SELECT count(*) FILTER (WHERE inserted) AS inserted, count(*) FILTER (WHERE NOT inserted) AS updated FROM up"""

LINK_SQL = """
UPDATE app.asset a SET parent_id = p.id, updated_at = now()
FROM asset_stage s JOIN app.asset p ON p.org_id = %(org)s AND p.source = %(source)s AND p.external_id = s.parent_ext
WHERE a.org_id = %(org)s AND a.source = %(source)s AND a.external_id = s.external_id
  AND a.id <> p.id AND a.parent_id IS DISTINCT FROM p.id"""

ORPHANS_SQL = """
SELECT s.n, s.external_id, s.parent_ext FROM asset_stage s
WHERE s.parent_ext IS NOT NULL AND NOT EXISTS (
  SELECT 1 FROM app.asset p WHERE p.org_id = %(org)s AND p.source = %(source)s AND p.external_id = s.parent_ext)
ORDER BY s.n"""

RETIRE_SQL = """
UPDATE app.asset a SET retired_at = now(), updated_at = now()
WHERE a.org_id = %(org)s AND a.source = %(source)s AND a.retired_at IS NULL
  AND NOT EXISTS (SELECT 1 FROM asset_stage s WHERE s.external_id = a.external_id)"""


def _text(rec: dict, col: str | None, limit: int) -> str | None:
    """A mapped column's value as text; blank is None (GDAL gives "" for an empty string field)."""
    v = rec.get(col) if col else None
    return None if v is None else str(v).strip()[:limit] or None


def prepare_assets(rows: Iterator[Raw], m: Mapping, result: Result) -> list[tuple]:
    """Rows ready to stage; rejects what can be judged without the database."""
    staged, seen = [], set()
    for r in rows:
        ext = r.fields.get(m.external_id)
        ext = None if ext is None else str(ext).strip() or None
        if r.reason:
            result.reject(r.n, ext, r.reason)
            continue
        if ext is None:
            result.reject(r.n, None, f"no {m.external_id}")
            continue
        if len(ext) > 200:
            result.reject(r.n, ext[:40], "id longer than 200 characters")
            continue
        if ext in seen:
            result.reject(r.n, ext, "the same id appears earlier in the file")
            continue
        type_ = _asset_type(m, r.fields)
        if type_ is None:
            result.reject(r.n, ext, "no usable asset type (letters, digits and _; or add it to type_map)")
            continue
        seen.add(ext)
        keep = m.attributes if m.attributes is not None else [k for k in r.fields if k not in m.used()]
        attrs = {k: r.fields.get(k) for k in keep if r.fields.get(k) not in (None, "")}
        staged.append((r.n, ext, type_, _text(r.fields, m.name, 200), _text(r.fields, m.parent, 200),
                       r.wkt, r.wkb, r.srid, json.dumps(attrs, default=str)))
    return staged


async def load_assets(conn, org_id, source: str, import_id: str | None, rows: Iterator[Raw], m: Mapping,
                      full: bool = False) -> Result:
    """Stages and upserts in the caller's transaction. Needs RLS context for org_id (or fv_owner)."""
    result = Result({"read": 0, "inserted": 0, "updated": 0, "unchanged": 0, "rejected": 0,
                     "linked": 0, "parent_missing": 0, "retired": 0})
    staged = prepare_assets(rows, m, result)
    result.counts["read"] = len(staged) + result.counts["rejected"]
    await conn.execute(STAGE_SQL)
    async with conn.cursor() as cur, cur.copy(
            "COPY asset_stage (n, external_id, asset_type, name, parent_ext, wkt, wkb, srid, attributes) "
            "FROM STDIN") as copy:
        for row in staged:
            await copy.write_row(row)
    await conn.execute("UPDATE asset_stage SET geom = app.try_geography(wkt, wkb, srid) "
                       "WHERE wkt IS NOT NULL OR wkb IS NOT NULL")
    bad = await (await conn.execute(
        "DELETE FROM asset_stage WHERE (wkt IS NOT NULL OR wkb IS NOT NULL) AND geom IS NULL "
        "RETURNING n, external_id")).fetchall()
    for b in sorted(bad, key=lambda b: _get(b, "n", 0)):
        result.reject(_get(b, "n", 0), _get(b, "external_id", 1), "geometry doesn't parse or is out of range")
    await conn.execute("ANALYZE asset_stage")
    p = {"org": org_id, "source": source, "imp": import_id}
    up = await (await conn.execute(UPSERT_SQL, p)).fetchone()
    result.counts["inserted"], result.counts["updated"] = _get(up, "inserted", 0), _get(up, "updated", 1)
    result.counts["linked"] = (await conn.execute(LINK_SQL, p)).rowcount
    for o in await (await conn.execute(ORPHANS_SQL, p)).fetchall():
        result.counts["parent_missing"] += 1
        if len(result.rejects) < MAX_REJECTS:
            result.rejects.append({"row": _get(o, "n", 0), "external_id": _get(o, "external_id", 1),
                                   "reason": f"parent {_get(o, 'parent_ext', 2)!r} not found; imported without it",
                                   "warning": True})
    if full:
        result.counts["retired"] = (await conn.execute(RETIRE_SQL, p)).rowcount
    total = await (await conn.execute("SELECT count(*) AS n FROM asset_stage")).fetchone()
    result.counts["unchanged"] = _get(total, "n", 0) - result.counts["inserted"] - result.counts["updated"]
    return result


def _get(row, key: str, i: int):
    return row[key] if isinstance(row, dict) else row[i]


# ---- customer counts and critical loads (plan 1.5) ---------------------------------------------------------

def _date(rec: dict, col: str | None, value: date | None) -> date | None:
    if col is None:
        return value
    v = rec.get(col)
    if v in (None, ""):
        return None
    try:
        return date.fromisoformat(str(v)[:10])
    except ValueError:
        return None


TRUE = {"1", "true", "t", "yes", "y"}

COUNT_STAGE_SQL = """
CREATE TEMP TABLE count_stage (n int, asset_ext text, customers int, as_of date, asset_id text) ON COMMIT DROP"""

COUNT_UPSERT_SQL = """
WITH up AS (
  INSERT INTO app.customer_count AS c (org_id, asset_id, customers, as_of, source, import_id)
  SELECT %(org)s, asset_id, customers, as_of, %(source)s, %(imp)s FROM count_stage WHERE asset_id IS NOT NULL
  ON CONFLICT (org_id, asset_id) DO UPDATE
    SET customers = EXCLUDED.customers, as_of = EXCLUDED.as_of, source = EXCLUDED.source,
        import_id = EXCLUDED.import_id
    WHERE (c.customers, c.as_of, c.source) IS DISTINCT FROM (EXCLUDED.customers, EXCLUDED.as_of, EXCLUDED.source)
  RETURNING (xmax = 0) AS inserted)
SELECT count(*) FILTER (WHERE inserted) AS inserted, count(*) FILTER (WHERE NOT inserted) AS updated FROM up"""


async def load_customer_counts(conn, org_id, source: str, import_id: str | None, rows: Iterator[Raw], m: Mapping,
                               full: bool = False) -> Result:
    """Customers per circuit or transformer, from a CIS export. Each row names an asset already in the
    register (by `asset_source` external id); a count for an asset we don't have is a reject."""
    result = Result({"read": 0, "inserted": 0, "updated": 0, "unchanged": 0, "rejected": 0, "removed": 0})
    staged, seen = [], set()
    for r in rows:
        result.counts["read"] += 1
        ext = _text(r.fields, m.external_id, 200)
        raw = r.fields.get(m.customers)
        try:
            customers = int(float(str(raw).replace(",", ""))) if raw not in (None, "") else None
        except ValueError:
            customers = None
        as_of = _date(r.fields, m.as_of, m.as_of_value)
        if ext is None:
            result.reject(r.n, None, f"no {m.external_id}")
        elif ext in seen:
            result.reject(r.n, ext, "the same asset appears earlier in the file")
        elif customers is None or customers < 0:
            result.reject(r.n, ext, "customers is not a whole number from 0")
        elif as_of is None:
            result.reject(r.n, ext, "no date (YYYY-MM-DD) for the count")
        else:
            seen.add(ext)
            staged.append((r.n, ext, customers, as_of))
    await conn.execute(COUNT_STAGE_SQL)
    async with conn.cursor() as cur, cur.copy("COPY count_stage (n, asset_ext, customers, as_of) FROM STDIN") as cp:
        for row in staged:
            await cp.write_row(row)
    p = {"org": org_id, "source": source, "imp": import_id, "asset_source": m.asset_source}
    await conn.execute("""UPDATE count_stage s SET asset_id = a.id FROM app.asset a
                          WHERE a.org_id = %(org)s AND a.source = %(asset_source)s AND a.external_id = s.asset_ext""", p)
    for b in await (await conn.execute("SELECT n, asset_ext FROM count_stage WHERE asset_id IS NULL ORDER BY n")).fetchall():
        result.reject(_get(b, "n", 0), _get(b, "asset_ext", 1),
                      f"no asset with this id in source {m.asset_source!r}: import the register first")
    up = await (await conn.execute(COUNT_UPSERT_SQL, p)).fetchone()
    result.counts["inserted"], result.counts["updated"] = _get(up, "inserted", 0), _get(up, "updated", 1)
    if full:
        result.counts["removed"] = (await conn.execute(
            """DELETE FROM app.customer_count c WHERE c.org_id = %(org)s AND c.source = %(source)s
               AND NOT EXISTS (SELECT 1 FROM count_stage s WHERE s.asset_id = c.asset_id)""", p)).rowcount
    matched = await (await conn.execute("SELECT count(*) AS n FROM count_stage WHERE asset_id IS NOT NULL")).fetchone()
    result.counts["unchanged"] = _get(matched, "n", 0) - result.counts["inserted"] - result.counts["updated"]
    return result


LOAD_STAGE_SQL = """
CREATE TEMP TABLE load_stage (n int, external_id text, name text, category text, restricted boolean,
  asset_ext text, source_date date, wkt text, wkb bytea, srid int, geom geography, asset_id text) ON COMMIT DROP"""

LOAD_UPSERT_SQL = """
WITH up AS (
  INSERT INTO app.critical_load AS c (org_id, category, name, geom, restricted, asset_id, source, source_date,
                                      external_id, import_id)
  SELECT %(org)s, category, name, geom, restricted, asset_id, %(source)s, source_date, external_id, %(imp)s
  FROM load_stage
  ON CONFLICT (org_id, source, external_id) DO UPDATE
    SET category = EXCLUDED.category, name = EXCLUDED.name, geom = EXCLUDED.geom, restricted = EXCLUDED.restricted,
        asset_id = EXCLUDED.asset_id, source_date = EXCLUDED.source_date, import_id = EXCLUDED.import_id
    WHERE (c.category, c.name, ST_AsEWKB(c.geom::geometry), c.restricted, c.asset_id, c.source_date)
          IS DISTINCT FROM (EXCLUDED.category, EXCLUDED.name, ST_AsEWKB(EXCLUDED.geom::geometry), EXCLUDED.restricted,
                            EXCLUDED.asset_id, EXCLUDED.source_date)
  RETURNING (xmax = 0) AS inserted)
SELECT count(*) FILTER (WHERE inserted) AS inserted, count(*) FILTER (WHERE NOT inserted) AS updated FROM up"""


async def load_critical_loads(conn, org_id, source: str, import_id: str | None, rows: Iterator[Raw], m: Mapping,
                              full: bool = False) -> Result:
    """Hospitals, water plants, emergency services, prisons, and the utility's own critical customers. A
    row marked `restricted` (residential critical care, D12) is stored, and only supervisors, admins and
    auditors ever read it (a RESTRICTIVE policy, migration 0020). Polygons are stored as a point inside."""
    result = Result({"read": 0, "inserted": 0, "updated": 0, "unchanged": 0, "rejected": 0, "removed": 0,
                     "restricted": 0, "asset_missing": 0})
    staged, seen = [], set()
    for r in rows:
        result.counts["read"] += 1
        ext, name = _text(r.fields, m.external_id, 200), _text(r.fields, m.name, 200)
        cat_raw = m.category_value if m.category is None else r.fields.get(m.category)
        cat = None if cat_raw is None else str(cat_raw).strip().lower().replace(" ", "_").replace("-", "_")
        restricted = (m.restricted_value if m.restricted is None
                      else str(r.fields.get(m.restricted) or "").strip().lower() in TRUE) or False
        when = _date(r.fields, m.source_date, m.source_date_value)
        if r.reason:
            result.reject(r.n, ext, r.reason)
        elif ext is None:
            result.reject(r.n, None, f"no {m.external_id}")
        elif ext in seen:
            result.reject(r.n, ext, "the same id appears earlier in the file")
        elif name is None:
            result.reject(r.n, ext, "no name")
        elif cat is None or not CODE.match(cat):
            result.reject(r.n, ext, "no usable category (letters, digits and _)")
        elif when is None:
            result.reject(r.n, ext, "no date (YYYY-MM-DD) for the data")
        elif r.wkt is None and r.wkb is None:
            result.reject(r.n, ext, "no location")
        else:
            seen.add(ext)
            staged.append((r.n, ext, name, cat, restricted, _text(r.fields, m.asset, 200), when, r.wkt, r.wkb,
                           r.srid))
    await conn.execute(LOAD_STAGE_SQL)
    async with conn.cursor() as cur, cur.copy(
            "COPY load_stage (n, external_id, name, category, restricted, asset_ext, source_date, wkt, wkb, srid) "
            "FROM STDIN") as cp:
        for row in staged:
            await cp.write_row(row)
    await conn.execute("UPDATE load_stage SET geom = ST_PointOnSurface(app.try_geography(wkt, wkb, srid)::geometry)"
                       "::geography")
    for b in await (await conn.execute("DELETE FROM load_stage WHERE geom IS NULL RETURNING n, external_id")).fetchall():
        result.reject(_get(b, "n", 0), _get(b, "external_id", 1), "geometry doesn't parse or is out of range")
    p = {"org": org_id, "source": source, "imp": import_id, "asset_source": m.asset_source}
    await conn.execute("""UPDATE load_stage s SET asset_id = a.id FROM app.asset a
                          WHERE a.org_id = %(org)s AND a.source = %(asset_source)s AND a.external_id = s.asset_ext""", p)
    for o in await (await conn.execute(
            "SELECT n, external_id, asset_ext FROM load_stage WHERE asset_ext IS NOT NULL AND asset_id IS NULL "
            "ORDER BY n")).fetchall():
        result.counts["asset_missing"] += 1
        if len(result.rejects) < MAX_REJECTS:
            result.rejects.append({"row": _get(o, "n", 0), "external_id": _get(o, "external_id", 1), "warning": True,
                                   "reason": f"feeding asset {_get(o, 'asset_ext', 2)!r} not found; imported without it"})
    up = await (await conn.execute(LOAD_UPSERT_SQL, p)).fetchone()
    result.counts["inserted"], result.counts["updated"] = _get(up, "inserted", 0), _get(up, "updated", 1)
    if full:
        result.counts["removed"] = (await conn.execute(
            """DELETE FROM app.critical_load c WHERE c.org_id = %(org)s AND c.source = %(source)s
               AND NOT EXISTS (SELECT 1 FROM load_stage s WHERE s.external_id = c.external_id)""", p)).rowcount
    total = await (await conn.execute(
        "SELECT count(*) AS n, count(*) FILTER (WHERE restricted) AS r FROM load_stage")).fetchone()
    result.counts["unchanged"] = _get(total, "n", 0) - result.counts["inserted"] - result.counts["updated"]
    result.counts["restricted"] = _get(total, "r", 1)
    return result


LOADERS = {"assets": load_assets, "customer_counts": load_customer_counts, "critical_loads": load_critical_loads}


async def run_import(conn, org_id, imp: dict, path: Path, pack_keys: dict | None = None) -> Result:
    """Runs one recorded import in the caller's transaction and records the outcome (not on failure). A
    data pack is verified against `pack_keys` first, and always replaces its older version's rows."""
    from . import datapack

    from . import publicdata

    m = Mapping.model_validate(imp["mapping"])
    m.check(imp["kind"], imp["format"])
    public = imp["kind"] in publicdata.KINDS
    loader = publicdata.LOADERS[imp["kind"]] if public else LOADERS[imp["kind"]]
    with tempfile.TemporaryDirectory(prefix="fv-pack-") as work:
        full, rows = imp["full_load"], None
        if imp["format"] == "datapack":
            pack = datapack.verify(path, pack_keys or {}, Path(work))
            if (pack.manifest["pack"], pack.manifest["kind"]) != (imp["source"], imp["kind"]):
                raise MappingError(f"this is the {pack.manifest['pack']!r} {pack.manifest['kind']} pack, "
                                   f"not {imp['source']!r} {imp['kind']}")
            m, full = Mapping.model_validate(datapack.mapping_for(pack)), True
            await conn.execute("UPDATE app.data_import SET pack = %s, mapping = %s WHERE org_id = %s AND id = %s",
                               (json.dumps({**pack.manifest, "kid": pack.kid}),
                                m.model_dump_json(exclude_none=True, exclude_defaults=True), org_id, imp["id"]))
            rows = read_gdal(pack.data, "geojson")
        elif public:
            rows = publicdata.read(imp["kind"], path, m)
        async with conn.transaction(force_rollback=imp["dry_run"]):
            result = await loader(conn, org_id, imp["source"], imp["id"],
                                  rows if rows is not None else read_file(path, imp["format"], m), m, full=full)
    await conn.execute(
        "UPDATE app.data_import SET status = 'done', counts = %s, rejects = %s, error = NULL, finished_at = now() "
        "WHERE org_id = %s AND id = %s",
        (json.dumps(result.counts), json.dumps(result.rejects), org_id, imp["id"]))
    return result


async def fail(conn, org_id, import_id: str, error: str) -> None:
    await conn.execute("UPDATE app.data_import SET status = 'failed', error = %s, finished_at = now() "
                       "WHERE org_id = %s AND id = %s", (error[:2000], org_id, import_id))


# ---- the job -----------------------------------------------------------------------------------------------

SELECT_SQL = "SELECT * FROM app.data_import WHERE org_id = %s AND id = %s"


@jobqueue.tasks.task(name="data_import", queue="import")
async def data_import(org_id: str, import_id: str) -> None:
    """Reads the uploaded file from the object store and runs the import. A redelivered job runs it again,
    which is harmless: a second run finds every row unchanged."""
    res = jobqueue.resources()
    async with res.db.tx(org_id) as conn:
        imp = await (await conn.execute(SELECT_SQL + " FOR UPDATE", (org_id, import_id))).fetchone()
        if imp is None or imp["status"] not in ("queued", "running"):
            return
        await conn.execute("UPDATE app.data_import SET status = 'running', started_at = now() "
                           "WHERE org_id = %s AND id = %s", (org_id, import_id))
    data = await res.store.get(imp["object_key"])
    with tempfile.TemporaryDirectory(prefix="fv-import-") as d:
        path = Path(d) / Path(imp["filename"]).name
        path.write_bytes(data)
        try:
            from .datapack import load_keys

            keys = load_keys(getattr(res.settings, "datapack_keys_file", None))
            async with res.db.tx(org_id) as conn:
                result = await run_import(conn, org_id, imp, path, keys)
                if not imp["dry_run"]:
                    await audit.record(conn, org_id, "job:import", "import.done", import_id,
                                       {"kind": imp["kind"], "source": imp["source"], **result.counts})
        except ValueError as e:   # MappingError, PackError, SignatureError: the file's fault, not ours
            async with res.db.tx(org_id) as conn:
                await fail(conn, org_id, import_id, str(e))
        except Exception as e:
            log.exception("import %s failed", import_id)
            async with res.db.tx(org_id) as conn:
                await fail(conn, org_id, import_id, f"internal error: {type(e).__name__}")
            raise


# ---- the API -----------------------------------------------------------------------------------------------

router = APIRouter(tags=["imports"])


class DataImportCreate(BaseModel):
    model_config = ConfigDict(extra="forbid")
    kind: Kind
    source: str = Field(pattern=r"^[a-z][a-z0-9_]{0,31}$")
    filename: str = Field(min_length=1, max_length=255)
    format: Format | None = None
    mapping: Mapping | None = Field(None, description="required, except for an OSM extract (fixed mapping)")
    dry_run: bool = False
    full: bool = False


def default_mapping(kind: str, fmt: str, source: str, mapping: Mapping | None) -> Mapping:
    """The mapping to record: an OSM extract's, a data pack's or a public file's fixed one, else the
    caller's, checked."""
    from . import publicdata

    if kind in publicdata.KINDS:
        want = publicdata.KINDS[kind][0]
        if source != want:
            raise MappingError(f"{kind} imports with source `{want}`")
        mapping = (mapping or Mapping()).model_copy(update={"external_id": publicdata.KINDS[kind][2]})
        mapping.check(kind, fmt)
        return mapping
    if fmt == "datapack":
        from .datapack import MAPPING as PACK_MAPPING

        if mapping is not None:
            raise MappingError("a data pack has a fixed mapping: leave `mapping` out")
        mapping = Mapping.model_validate(PACK_MAPPING)
    if fmt == "osm":
        if kind != "assets" or source != "osm":
            raise MappingError("an OSM extract imports assets with source `osm`")
        mapping = mapping or Mapping.model_validate(OSM_MAPPING)
    if mapping is None:
        raise MappingError("give a mapping of the file's columns")
    mapping.check(kind, fmt)
    return mapping


def view(row: dict) -> dict:
    return {"id": row["id"], "kind": row["kind"], "source": row["source"], "format": row["format"],
            "filename": row["filename"], "mapping": row["mapping"], "dry_run": row["dry_run"],
            "full": row["full_load"], "status": row["status"],
            "sha256": row["sha256"].hex() if row["sha256"] else None, "size": row["size"],
            "counts": row["counts"], "rejects": row["rejects"] or [], "error": row["error"], "pack": row["pack"],
            "created_at": row["created_at"], "started_at": row["started_at"], "finished_at": row["finished_at"]}


@router.post("/data-imports", operation_id="createDataImport", status_code=201)
async def create_import(body: DataImportCreate, request: Request, p: Principal = Depends(permit("data.import"))):
    """Describes an import; the file follows with `PUT /data-imports/{id}/file`."""
    try:
        fmt = body.format or detect_format(body.filename)
        mapping = default_mapping(body.kind, fmt, body.source, body.mapping)
    except MappingError as e:
        raise ApiError(422, "invalid_mapping", str(e)) from e
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(
            """INSERT INTO app.data_import (org_id, kind, source, format, filename, mapping, dry_run, full_load,
                 created_by) VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s) RETURNING *""",
            (p.org_id, body.kind, body.source, fmt, body.filename, mapping.model_dump_json(exclude_none=True, exclude_defaults=True),
             body.dry_run, body.full, p.user_id))).fetchone()
    return view(row)


@router.put("/data-imports/{import_id}/file", operation_id="putDataImportFile", status_code=202)
async def put_import_file(import_id: str, request: Request, p: Principal = Depends(permit("data.import"))):
    """The file itself, as the request body. Queues the import; poll `GET /data-imports/{id}`."""
    cap = request.app.state.settings.import_max_bytes
    if int(request.headers.get("content-length") or 0) > cap:
        raise ApiError(413, "too_large", f"imports are limited to {cap} bytes")
    buf = bytearray()
    async for chunk in request.stream():
        buf += chunk
        if len(buf) > cap:
            raise ApiError(413, "too_large", f"imports are limited to {cap} bytes")
    if not buf:
        raise ApiError(400, "empty_body", "send the file as the request body")
    data = bytes(buf)
    db = request.app.state.db
    async with db.as_principal(p, request.state.request_id) as conn:
        imp = await (await conn.execute(SELECT_SQL, (p.org_id, import_id))).fetchone()
        if imp is None:
            raise not_found()
        if imp["status"] != "awaiting_file":
            raise ApiError(409, "file_already_sent", "this import already has its file; start a new import")
    key = f"imports/{p.org_id}/{import_id}/{Path(imp['filename']).name}"
    await request.app.state.store.put(key, data, "application/octet-stream")
    async with db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(
            """UPDATE app.data_import SET status = 'queued', object_key = %s, sha256 = %s, size = %s
               WHERE org_id = %s AND id = %s AND status = 'awaiting_file' RETURNING *""",
            (key, hashlib.sha256(data).digest(), len(data), p.org_id, import_id))).fetchone()
        if row is None:
            raise ApiError(409, "file_already_sent", "this import already has its file; start a new import")
        await jobqueue.enqueue(conn, "fv:data_import", queue="import",
                               args={"org_id": str(p.org_id), "import_id": import_id}, key=f"import:{import_id}")
        await audit.record(conn, p.org_id, str(p.user_id), "import.queued", import_id,
                           {"kind": row["kind"], "source": row["source"], "sha256": row["sha256"].hex(),
                            "dry_run": row["dry_run"]}, request.state.request_id)
    return view(row)


@router.get("/data-imports/{import_id}", operation_id="getDataImport")
async def get_import(import_id: str, request: Request, p: Principal = Depends(permit("data.import"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(SELECT_SQL, (p.org_id, import_id))).fetchone()
    if row is None:
        raise not_found()
    return view(row)


@router.get("/data-imports", operation_id="listDataImports")
async def list_imports(request: Request, p: Principal = Depends(permit("data.import"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            "SELECT * FROM app.data_import WHERE org_id = %s ORDER BY created_at DESC LIMIT 100",
            (p.org_id,))).fetchall()
    return {"imports": [view(r) for r in rows]}
