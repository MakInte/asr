"""Write features as CSV, GeoJSON, KML or a zipped Shapefile (plan 5.2). Pure: no database, no network.

A feature is a dict of field values plus `geometry`, a GeoJSON geometry (WGS 84) or None. `fields` says
which values to write, in order, with their types; a field the caller may not see is simply not in
`fields`, so no writer can leak it.

* CSV: one column per field, then `lon`, `lat` for a point layer or `wkt` for any other. A text cell that
  a spreadsheet would run as a formula (`=`, `+`, `-`, `@`, tab, CR) gets a leading `'`.
* GeoJSON: an RFC 7946 FeatureCollection.
* KML 2.2: one Placemark per feature, values in ExtendedData.
* Shapefile: GDAL (pyogrio's bundled one) writes it; a zip holds .shp, .shx, .dbf, .prj and .cpg (UTF-8).
  A shapefile holds one kind of geometry, so a mixed layer becomes up to three: `_points`, `_lines`,
  `_polygons`. DBF names are 10 characters at most (`Field.short`), and a time is ISO 8601 text, since a
  DBF date has no time of day.

Coordinates are written to 7 decimals (about 1 cm).
"""

from __future__ import annotations

import csv
import io
import json
import os
import struct
import tempfile
import zipfile
from collections.abc import Iterable, Sequence
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Any, Literal
from xml.sax.saxutils import escape, quoteattr

FieldType = Literal["string", "integer", "number", "boolean", "datetime"]
FORMATS = ("csv", "geojson", "kml", "shapefile")
MEDIA = {"csv": "text/csv; charset=utf-8", "geojson": "application/geo+json",
         "kml": "application/vnd.google-earth.kml+xml", "shapefile": "application/zip"}
SUFFIX = {"csv": "csv", "geojson": "geojson", "kml": "kml", "shapefile": "zip"}
ZIP_TIME = (1980, 1, 1, 0, 0, 0)   # fixed, so the same features give the same bytes


@dataclass(frozen=True)
class Field:
    name: str
    type: FieldType
    short: str = ""   # DBF name, ≤ 10 characters; the name itself when it fits

    @property
    def dbf(self) -> str:
        return self.short or self.name


def value(v: Any, t: FieldType) -> Any:
    """A value as JSON would carry it: times as ISO 8601 UTC text."""
    if v is None:
        return None
    if t == "datetime":
        if isinstance(v, datetime):
            return v.astimezone(timezone.utc).isoformat().replace("+00:00", "Z")
        return str(v)
    if t == "integer":
        return int(v)
    if t == "number":
        return float(v)
    if t == "boolean":
        return bool(v)
    return str(v)


def _num(x: float) -> str:
    s = f"{x:.7f}".rstrip("0").rstrip(".")
    return "0" if s in ("-0", "") else s


def _round(c: Any) -> Any:
    if isinstance(c, (int, float)):
        return round(float(c), 7)
    return [_round(x) for x in c]


# ---- geometry ----------------------------------------------------------------------------------------------

def _wkt_pos(p: Sequence[float]) -> str:
    return " ".join(_num(x) for x in p[:2])


def _wkt_ring(r: Sequence) -> str:
    return "(" + ", ".join(_wkt_pos(p) for p in r) + ")"


def _wkt_poly(rings: Sequence) -> str:
    return "(" + ", ".join(_wkt_ring(r) for r in rings) + ")"


def to_wkt(g: dict | None) -> str:
    if g is None:
        return ""
    t, c = g["type"], g.get("coordinates")
    if t == "Point":
        return f"POINT ({_wkt_pos(c)})"
    if t == "LineString":
        return f"LINESTRING {_wkt_ring(c)}"
    if t == "Polygon":
        return f"POLYGON {_wkt_poly(c)}"
    if t == "MultiPoint":
        return "MULTIPOINT (" + ", ".join(f"({_wkt_pos(p)})" for p in c) + ")"
    if t == "MultiLineString":
        return "MULTILINESTRING (" + ", ".join(_wkt_ring(r) for r in c) + ")"
    if t == "MultiPolygon":
        return "MULTIPOLYGON (" + ", ".join(_wkt_poly(p) for p in c) + ")"
    if t == "GeometryCollection":
        return "GEOMETRYCOLLECTION (" + ", ".join(to_wkt(x) for x in g["geometries"]) + ")"
    raise ValueError(f"unknown geometry type {t}")


def _kml_coords(ps: Sequence) -> str:
    return "<coordinates>" + " ".join(f"{_num(p[0])},{_num(p[1])}" for p in ps) + "</coordinates>"


def _kml_poly(rings: Sequence) -> str:
    out = "<Polygon><outerBoundaryIs><LinearRing>" + _kml_coords(rings[0]) + "</LinearRing></outerBoundaryIs>"
    out += "".join("<innerBoundaryIs><LinearRing>" + _kml_coords(r) + "</LinearRing></innerBoundaryIs>"
                   for r in rings[1:])
    return out + "</Polygon>"


def to_kml(g: dict | None) -> str:
    if g is None:
        return ""
    t, c = g["type"], g.get("coordinates")
    if t == "Point":
        return "<Point>" + _kml_coords([c]) + "</Point>"
    if t == "LineString":
        return "<LineString>" + _kml_coords(c) + "</LineString>"
    if t == "Polygon":
        return _kml_poly(c)
    parts = {"MultiPoint": lambda: ["<Point>" + _kml_coords([p]) + "</Point>" for p in c],
             "MultiLineString": lambda: ["<LineString>" + _kml_coords(r) + "</LineString>" for r in c],
             "MultiPolygon": lambda: [_kml_poly(p) for p in c],
             "GeometryCollection": lambda: [to_kml(x) for x in g["geometries"]]}
    if t not in parts:
        raise ValueError(f"unknown geometry type {t}")
    return "<MultiGeometry>" + "".join(parts[t]()) + "</MultiGeometry>"


FAMILY = {"Point": "points", "MultiPoint": "points", "LineString": "lines", "MultiLineString": "lines",
          "Polygon": "polygons", "MultiPolygon": "polygons"}
WKB_TYPE = {"Point": 1, "LineString": 2, "Polygon": 3, "MultiPoint": 4, "MultiLineString": 5, "MultiPolygon": 6}


def to_wkb(g: dict) -> bytes:
    """Little-endian 2D WKB."""
    t, c = g["type"], g["coordinates"]
    head = struct.pack("<BI", 1, WKB_TYPE[t])
    pt = lambda p: struct.pack("<2d", float(p[0]), float(p[1]))  # noqa: E731
    seq = lambda ps: struct.pack("<I", len(ps)) + b"".join(pt(p) for p in ps)  # noqa: E731
    poly = lambda rs: struct.pack("<I", len(rs)) + b"".join(seq(r) for r in rs)  # noqa: E731
    if t == "Point":
        return head + pt(c)
    if t == "LineString":
        return head + seq(c)
    if t == "Polygon":
        return head + poly(c)
    single = {"MultiPoint": "Point", "MultiLineString": "LineString", "MultiPolygon": "Polygon"}[t]
    return head + struct.pack("<I", len(c)) + b"".join(to_wkb({"type": single, "coordinates": x}) for x in c)


def _multi(g: dict) -> dict:
    if g["type"].startswith("Multi"):
        return g
    return {"type": "Multi" + g["type"], "coordinates": [g["coordinates"]]}


# ---- writers -----------------------------------------------------------------------------------------------

FORMULA = ("=", "+", "-", "@", "\t", "\r")


def write_csv(fields: Sequence[Field], features: Iterable[dict], points: bool) -> bytes:
    buf = io.StringIO(newline="")
    w = csv.writer(buf, lineterminator="\r\n")
    w.writerow([f.name for f in fields] + (["lon", "lat"] if points else ["wkt"]))
    for ft in features:
        row = []
        for f in fields:
            v = value(ft.get(f.name), f.type)
            if v is None:
                row.append("")
            elif f.type == "boolean":
                row.append("true" if v else "false")
            elif f.type == "string" and v.startswith(FORMULA):
                row.append("'" + v)
            elif f.type == "number":
                row.append(repr(v))
            else:
                row.append(str(v))
        g = ft.get("geometry")
        if points:
            row += [_num(g["coordinates"][0]), _num(g["coordinates"][1])] if g else ["", ""]
        else:
            row.append(to_wkt(g))
        w.writerow(row)
    return buf.getvalue().encode("utf-8")


def feature_json(fields: Sequence[Field], ft: dict, id_field: str = "id") -> dict:
    g = ft.get("geometry")
    out: dict[str, Any] = {"type": "Feature"}
    if id_field in ft:
        out["id"] = ft[id_field]
    out["geometry"] = {**g, "coordinates": _round(g["coordinates"])} if g and "coordinates" in g else g
    out["properties"] = {f.name: value(ft.get(f.name), f.type) for f in fields}
    return out


def write_geojson(fields: Sequence[Field], features: Iterable[dict], meta: dict | None = None) -> bytes:
    doc = {"type": "FeatureCollection", **(meta or {}), "features": [feature_json(fields, f) for f in features]}
    return (json.dumps(doc, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")


def write_kml(name: str, fields: Sequence[Field], features: Iterable[dict], description: str = "") -> bytes:
    out = ['<?xml version="1.0" encoding="UTF-8"?>',
           '<kml xmlns="http://www.opengis.net/kml/2.2"><Document>', f"<name>{escape(name)}</name>"]
    if description:
        out.append(f"<description>{escape(description)}</description>")
    for ft in features:
        data = []
        for f in fields:
            v = value(ft.get(f.name), f.type)
            text = "" if v is None else ("true" if v is True else "false" if v is False else str(v))
            data.append(f"<Data name={quoteattr(f.name)}><value>{escape(text)}</value></Data>")
        out.append(f"<Placemark><name>{escape(str(ft.get('id', '')))}</name>"
                   f"<ExtendedData>{''.join(data)}</ExtendedData>{to_kml(ft.get('geometry'))}</Placemark>")
    out.append("</Document></kml>")
    return ("\n".join(out) + "\n").encode("utf-8")


def _dbf_column(f: Field, vals: list[Any]):
    import numpy as np

    vals = [value(v, f.type) for v in vals]
    if f.type == "integer":
        if any(v is None for v in vals):
            return np.array([np.nan if v is None else float(v) for v in vals], dtype="float64")
        return np.array(vals, dtype="int64")
    if f.type == "number":
        return np.array([np.nan if v is None else v for v in vals], dtype="float64")
    if f.type == "boolean":
        return np.array([None if v is None else ("T" if v else "F") for v in vals], dtype=object)
    return np.array(vals, dtype=object)


def write_shapefile(name: str, fields: Sequence[Field], features: Sequence[dict], default: str = "points") -> bytes:
    import numpy as np
    from pyogrio.raw import write

    groups: dict[str, list[dict]] = {}
    for ft in features:
        g = ft.get("geometry")
        if g is not None and g["type"] not in FAMILY:
            raise ValueError(f"a shapefile can't hold a {g['type']}")
        groups.setdefault(FAMILY[g["type"]] if g else default, []).append(ft)
    if not groups:
        groups[default] = []
    names = [f.dbf for f in fields]
    if len(set(names)) != len(names) or any(len(n) > 10 for n in names):
        raise ValueError("DBF field names must be unique and at most 10 characters")
    out = io.BytesIO()
    with tempfile.TemporaryDirectory() as tmp, zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        for family in ("points", "lines", "polygons"):
            if family not in groups:
                continue
            rows = groups[family]
            geoms = [ft.get("geometry") for ft in rows]
            multi = family != "points" or any(g and g["type"] == "MultiPoint" for g in geoms)
            gtype = {"points": "Point", "lines": "LineString", "polygons": "Polygon"}[family]
            gtype = "Multi" + gtype if multi else gtype
            wkb = np.array([None if g is None else to_wkb(_multi(g) if multi else g) for g in geoms], dtype=object)
            base = name if len(groups) == 1 else f"{name}_{family}"
            write(os.path.join(tmp, base + ".shp"), wkb, [_dbf_column(f, [ft.get(f.name) for ft in rows])
                                                          for f in fields], names, driver="ESRI Shapefile",
                  geometry_type=gtype, crs="EPSG:4326", encoding="UTF-8")
            for ext in ("shp", "shx", "dbf", "prj", "cpg"):
                path = os.path.join(tmp, f"{base}.{ext}")
                if os.path.exists(path):
                    info = zipfile.ZipInfo(f"{base}.{ext}", ZIP_TIME)
                    info.compress_type = zipfile.ZIP_DEFLATED
                    with open(path, "rb") as fh:
                        z.writestr(info, fh.read())
    return out.getvalue()
