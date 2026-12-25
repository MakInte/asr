"""Write features as CSV, GeoJSON, KML, GPX or a zipped Shapefile (plan 5.2, T7.34). Pure: no database, no network.

A feature is a dict of field values plus `geometry`, a GeoJSON geometry (WGS 84) or None. `fields` says
which values to write, in order, with their types; a field the caller may not see is simply not in
`fields`, so no writer can leak it.

* CSV: one column per field, then `lon`, `lat` for a point layer or `wkt` for any other. A text cell that
  a spreadsheet would run as a formula (`=`, `+`, `-`, `@`, tab, CR) gets a leading `'`.
* GeoJSON: an RFC 7946 FeatureCollection.
* KML 2.2: one Placemark per feature, values in ExtendedData.
* GPX 1.1, for handheld GPS units and navigation apps: a point is a waypoint (`wpt`), a line a track (`trk`),
  a polygon a track whose segments are its closed rings (`<type>polygon</type>`). The values are in the
  waypoint's or track's `desc` as `name: value` lines and again in `extensions` (`rs:field`, namespace
  `GPX_NS`), so a GPS shows them and a script can read them back. A feature with no geometry can't be in a
  GPX file and is left out (`write_gpx` returns how many). `Track`s, timed points from a device trail, come
  after the features' tracks. GPX wants every `wpt` before any `trk`, so waypoints are written first.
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
FORMATS = ("csv", "geojson", "kml", "gpx", "shapefile")
MEDIA = {"csv": "text/csv; charset=utf-8", "geojson": "application/geo+json",
         "kml": "application/vnd.google-earth.kml+xml", "gpx": "application/gpx+xml", "shapefile": "application/zip"}
SUFFIX = {"csv": "csv", "geojson": "geojson", "kml": "kml", "gpx": "gpx", "shapefile": "zip"}
GPX_NS = "https://rscribe.invalid/gpx/1"   # the extensions' namespace: a name, never fetched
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


@dataclass(frozen=True)
class TrackPoint:
    lon: float
    lat: float
    time: datetime | None = None
    ele: float | None = None


@dataclass(frozen=True)
class Track:
    """Timed points, as a device trail gives them: one `trk`, a new segment wherever `breaks` says."""
    name: str
    points: Sequence[TrackPoint]
    description: str = ""
    breaks: frozenset[int] = frozenset()   # indexes of points that start a new segment


SEGMENT_GAP_S = 300   # a track starts a new segment after this long without a point, or when the phone restarted


def segment_breaks(points: Sequence[tuple[datetime, Any]], gap_s: float = SEGMENT_GAP_S) -> frozenset[int]:
    """`Track.breaks` for timed points given as (time, boot) in order."""
    return frozenset(i for i in range(1, len(points))
                     if points[i][1] != points[i - 1][1] or (points[i][0] - points[i - 1][0]).total_seconds() > gap_s)


def _gpx_pt(tag: str, lon: float, lat: float, inner: str = "") -> str:
    if not (-180 <= lon <= 180 and -90 <= lat <= 90):
        raise ValueError(f"a GPX point must be within -180..180, -90..90: {lon}, {lat}")
    return f'<{tag} lat="{_num(lat)}" lon="{_num(lon)}">{inner}</{tag}>' if inner else \
        f'<{tag} lat="{_num(lat)}" lon="{_num(lon)}"/>'


def _gpx_time(t: datetime | None) -> str:
    return "" if t is None else "<time>" + value(t, "datetime") + "</time>"


def _gpx_text(fields: Sequence[Field], ft: dict) -> tuple[str, str]:
    """The feature's values as `desc` lines and as `rs:field` extensions."""
    lines, ext = [], []
    for f in fields:
        v = value(ft.get(f.name), f.type)
        if v is None:
            continue
        text = "true" if v is True else "false" if v is False else str(v)
        lines.append(f"{f.name}: {text}")
        ext.append(f"<rs:field name={quoteattr(f.name)}>{escape(text)}</rs:field>")
    desc = "<desc>" + escape("\n".join(lines)) + "</desc>" if lines else ""
    return desc, "<extensions>" + "".join(ext) + "</extensions>" if ext else ""


def _gpx_parts(g: dict) -> tuple[list[Sequence[float]], list[list[Sequence]], bool]:
    """A geometry's points, its line strings and whether those are polygon rings."""
    t, c = g["type"], g.get("coordinates")
    if t == "Point":
        return [c], [], False
    if t == "MultiPoint":
        return list(c), [], False
    if t == "LineString":
        return [], [list(c)], False
    if t == "MultiLineString":
        return [], [list(r) for r in c], False
    if t == "Polygon":
        return [], [list(r) for r in c], True
    if t == "MultiPolygon":
        return [], [list(r) for p in c for r in p], True
    if t == "GeometryCollection":
        pts, lines, poly = [], [], False
        for x in g["geometries"]:
            a, b, c2 = _gpx_parts(x)
            pts += a
            lines += b
            poly = poly or c2
        return pts, lines, poly
    raise ValueError(f"unknown geometry type {t}")


def write_gpx(name: str, fields: Sequence[Field], features: Iterable[dict], description: str = "",
              tracks: Sequence[Track] = (), time_field: str | None = None) -> tuple[bytes, int]:
    """GPX 1.1 (module doc). Returns the file and how many features were left out for having no geometry.
    `time_field` names the field whose value is a waypoint's `time`."""
    wpts, trks, skipped = [], [], 0
    for ft in features:
        g = ft.get("geometry")
        if g is None:
            skipped += 1
            continue
        label = "<name>" + escape(str(ft.get("id", ""))) + "</name>"
        desc, ext = _gpx_text(fields, ft)
        at = ft.get(time_field) if time_field else None
        at = at if isinstance(at, datetime) else (datetime.fromisoformat(at.replace("Z", "+00:00"))
                                                  if isinstance(at, str) and at else None)
        pts, lines, poly = _gpx_parts(g)
        for p in pts:
            wpts.append(_gpx_pt("wpt", p[0], p[1], _gpx_time(at) + label + desc + ext))
        if lines:
            segs = "".join("<trkseg>" + "".join(_gpx_pt("trkpt", p[0], p[1]) for p in r) + "</trkseg>" for r in lines)
            trks.append("<trk>" + label + desc + ("<type>polygon</type>" if poly else "") + ext + segs + "</trk>")
    for tr in tracks:
        segs, cur = [], []
        for i, p in enumerate(tr.points):
            if i in tr.breaks and cur:
                segs.append(cur)
                cur = []
            ele = "" if p.ele is None else f"<ele>{round(float(p.ele), 1)}</ele>"
            cur.append(_gpx_pt("trkpt", p.lon, p.lat, ele + _gpx_time(p.time)))
        if cur:
            segs.append(cur)
        trks.append("<trk><name>" + escape(tr.name) + "</name>"
                    + ("<desc>" + escape(tr.description) + "</desc>" if tr.description else "")
                    + "".join("<trkseg>" + "".join(s) + "</trkseg>" for s in segs) + "</trk>")
    head = ('<?xml version="1.0" encoding="UTF-8"?>\n'
            f'<gpx version="1.1" creator="Rscribe" xmlns="http://www.topografix.com/GPX/1/1" xmlns:rs="{GPX_NS}">'
            "<metadata><name>" + escape(name) + "</name>"
            + ("<desc>" + escape(description) + "</desc>" if description else "") + "</metadata>")
    return ("\n".join([head, *wpts, *trks, "</gpx>"]) + "\n").encode("utf-8"), skipped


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
