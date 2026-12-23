"""Layer exports (plan 5.2): golden files per format, then the endpoint's role filter. All synthetic.

Regenerate the golden files after a deliberate change with FV_UPDATE_GOLDEN=1, and check the diff by hand.
A DBF header carries the day it was written (bytes 1-3), so the shapefile golden file hashes the rest.
"""

from __future__ import annotations

import csv
import hashlib
import io
import json
import math
import os
import random
import tempfile
import uuid
import zipfile
from xml.etree import ElementTree

import pytest

from fieldvoice_api.exports import EXPORT_LAYERS
from fieldvoice_api.geoformats import (Track, TrackPoint, segment_breaks, write_csv, write_geojson, write_gpx, write_kml,
                                      write_shapefile)

from .conftest import Caller
from .test_operations import org_w  # noqa: F401 - fixture

GOLDEN = os.path.join(os.path.dirname(__file__), "fixtures", "exports")
INPUT = json.load(open(os.path.join(GOLDEN, "input.json"), encoding="utf-8"))
KML = "{http://www.opengis.net/kml/2.2}"
GPX = "{http://www.topografix.com/GPX/1/1}"
RS = "{https://rscribe.invalid/gpx/1}"


def shapefile_digest(data: bytes) -> dict:
    """What a shapefile zip holds, readable: file hashes (DBF without its date) and the rows GDAL reads back."""
    from pyogrio.raw import read

    out: dict = {}
    with zipfile.ZipFile(io.BytesIO(data)) as z, tempfile.TemporaryDirectory() as tmp:
        z.extractall(tmp)
        for name in z.namelist():
            raw = z.read(name)
            out[name] = hashlib.sha256(raw[:1] + raw[4:] if name.endswith(".dbf") else raw).hexdigest()
            if name.endswith(".shp"):
                meta, _, geoms, cols = read(os.path.join(tmp, name))
                out[name[:-4]] = {
                    "geometry_type": meta["geometry_type"], "fields": list(meta["fields"]),
                    "rows": [[None if v is None or (isinstance(v, float) and math.isnan(v)) else
                              (v.item() if hasattr(v, "item") else v) for v in row] for row in zip(*cols, strict=True)],
                    "geometry_bytes": [None if g is None else len(g) for g in geoms]}
            if name.endswith((".prj", ".cpg")):
                out[name + ":text"] = raw.decode()
    return out


def rendered(layer: str, fmt: str) -> str:
    spec = EXPORT_LAYERS[layer]
    fields = [c.field for c in spec.cols]
    rows = INPUT[layer]
    if fmt == "csv":
        return write_csv(fields, rows, spec.points).decode()
    if fmt == "geojson":
        return json.dumps(json.loads(write_geojson(fields, rows)), indent=1, ensure_ascii=False) + "\n"
    if fmt == "kml":
        return write_kml(spec.title, fields, rows, "synthetic golden data").decode()
    if fmt == "gpx":
        return write_gpx(spec.title, fields, rows, "synthetic golden data", time_field="created_at")[0].decode()
    return json.dumps(shapefile_digest(write_shapefile(layer, fields, rows, spec.null_family)),
                      indent=1, sort_keys=True) + "\n"


@pytest.mark.parametrize("layer", ["faults", "assets"])
@pytest.mark.parametrize("fmt", ["csv", "geojson", "kml", "gpx", "shapefile"])
def test_writers_match_the_golden_files(layer, fmt):
    got = rendered(layer, fmt)
    path = os.path.join(GOLDEN, f"{layer}.{fmt}" + (".json" if fmt == "shapefile" else ""))
    if os.environ.get("FV_UPDATE_GOLDEN"):
        with open(path, "w", encoding="utf-8", newline="") as fh:
            fh.write(got)
    with open(path, encoding="utf-8", newline="") as fh:
        assert got == fh.read()


def test_the_golden_outputs_say_what_they_should():
    rows = list(csv.reader(io.StringIO(rendered("faults", "csv"))))
    assert rows[0][-2:] == ["lon", "lat"] and len(rows) == 4
    assert rows[1][rows[0].index("note")].startswith("'=")          # a formula is not run by a spreadsheet
    assert rows[3][rows[0].index("note")].startswith("'-1")
    assert rows[1][-2:] == ["-97.1234568", "35.5"]                   # 7 decimals
    assert rows[2][rows[0].index("note")] == 'Line on road, "live"?\nKeep back <30 ft> & call'
    assets = list(csv.reader(io.StringIO(rendered("assets", "csv"))))
    assert assets[0][-1] == "wkt" and assets[4][-1] == "" and assets[5][-1].startswith("MULTILINESTRING ((")
    doc = ElementTree.fromstring(rendered("faults", "kml").encode())
    assert len(doc.findall(f".//{KML}Placemark")) == 3
    shp = json.loads(rendered("assets", "shapefile"))
    assert {k for k in shp if k.endswith(".shp")} == {"assets_points.shp", "assets_lines.shp", "assets_polygons.shp"}
    assert shp["assets_points.prj:text"].startswith('GEOGCS["GCS_WGS_1984"')
    assert shp["assets_points"]["rows"][1][0] == "ast_0010" and shp["assets_points"]["geometry_bytes"][1] is None
    assert shp["assets_lines"]["geometry_type"] in ("LineString", "MultiLineString")


@pytest.mark.parametrize("layer", list(EXPORT_LAYERS))
def test_every_column_fits_a_dbf(layer):
    names = [c.field.dbf for c in EXPORT_LAYERS[layer].cols]
    assert len(set(names)) == len(names) and all(len(n) <= 10 for n in names)


def _get(client, caller, layer, fmt, **params):
    return client.get(f"/api/v1/exports/{layer}", headers=caller.read, params={"format": fmt, **params})


def test_exports_leave_out_what_the_caller_may_not_see(client, org_w, superuser):
    boss, worker = Caller(client, org="W", roles=("supervisor",)), Caller(client, org="W")
    assert client.get("/api/v1/config", headers=worker.read).status_code == 200
    lon, lat, tag = round(random.uniform(-110, -85), 4), round(random.uniform(33, 44), 4), uuid.uuid4().hex[:8]
    bbox = f"{lon},{lat},{lon + 0.01},{lat + 0.01}"
    filed = []
    for dx in (0.002, 0.004):
        r = client.post("/api/v1/hazard-flags", headers=worker.read, json={
            "hazard_type": "tree_on_line", "severity": "high", "confirm_new": True, "note": "=1+1",
            "point": {"type": "Point", "coordinates": [lon + dx, lat + 0.005]}})
        assert r.status_code == 201, r.text
        filed.append(r.json()["id"])
    drill = client.post("/api/v1/storm-events", headers=boss.read, json={"name": f"Drill {tag}", "exercise": True})
    org = str(org_w)
    superuser.execute("UPDATE app.hazard_flag SET storm_event_id = %s WHERE org_id = %s AND id = %s",
                      (drill.json()["id"], org, filed[1]))
    asset = superuser.execute("INSERT INTO app.asset (org_id, source, external_id, asset_type, geom) VALUES "
                              "(%s, 'gis', %s, 'transformer', ST_SetSRID(ST_MakePoint(%s, %s), 4326)::geography) "
                              "RETURNING id", (org, f"T-{tag}", lon + 0.005, lat + 0.005)).fetchone()[0]
    superuser.execute("INSERT INTO app.customer_count (org_id, asset_id, customers, as_of, source) "
                      "VALUES (%s, %s, 42, '2026-12-01', 'synthetic')", (org, asset))

    # The worker gets the rows but not who filed them; the supervisor gets the names.
    r = _get(client, worker, "faults", "csv", bbox=bbox)
    assert r.status_code == 200, r.text
    assert r.headers["content-type"].startswith("text/csv") and "attachment" in r.headers["content-disposition"]
    rows = list(csv.DictReader(io.StringIO(r.text)))
    assert [x["id"] for x in rows] == [filed[0]]                         # the drill's fault is left out
    assert "identified_by" not in rows[0] and rows[0]["note"] == "'=1+1"
    assert "identified_by" not in r.headers["x-export-columns"]
    rows = list(csv.DictReader(io.StringIO(_get(client, boss, "faults", "csv", bbox=bbox).text)))
    assert rows[0]["identified_by"] == worker.sub and rows[0]["resolved_by"] == ""
    drilled = _get(client, boss, "faults", "kml", bbox=bbox, storm_event_id=drill.json()["id"])
    doc = ElementTree.fromstring(drilled.content)
    assert [p.find(f"{KML}name").text for p in doc.findall(f".//{KML}Placemark")] == [filed[1]]
    assert "exercise data" in doc.find(f"{KML}Document/{KML}description").text

    def props(caller):
        r = _get(client, caller, "assets", "geojson", bbox=bbox)
        assert r.status_code == 200 and r.headers["content-type"] == "application/geo+json"
        [f] = [f for f in r.json()["features"] if f["id"] == asset]
        return f["properties"]
    assert "customers" not in props(worker)
    assert props(boss)["customers"] == 42

    shp = shapefile_digest(_get(client, worker, "faults", "shapefile", bbox=bbox).content)
    assert "ident_by" not in shp["faults"]["fields"] and shp["faults"]["rows"][0][0] == filed[0]
    shp = shapefile_digest(_get(client, boss, "faults", "shapefile", bbox=bbox).content)
    assert "ident_by" in shp["faults"]["fields"]

    audited = superuser.execute(
        "SELECT actor, detail FROM app.audit_event WHERE org_id = %s AND action = 'export.download' "
        "AND subject = 'faults' ORDER BY seq DESC LIMIT 1", (org,)).fetchone()
    assert audited[1]["format"] == "shapefile" and "identified_by" in audited[1]["columns"]

    # Refused
    assert _get(client, worker, "faults", "csv", bbox="1,2,3").status_code == 400
    assert _get(client, worker, "faults", "csv", bbox="10,0,5,1").status_code == 400
    assert _get(client, worker, "assets", "csv", **{"from": "2026-01-01T00:00:00Z"}).status_code == 400
    assert _get(client, worker, "assets", "csv", storm_event_id=drill.json()["id"]).status_code == 400
    assert _get(client, worker, "faults", "csv", storm_event_id=f"stm_{'0' * 32}").status_code == 404
    assert _get(client, worker, "faults", "xlsx").status_code == 400
    assert _get(client, worker, "users", "csv").status_code in (400, 404)
