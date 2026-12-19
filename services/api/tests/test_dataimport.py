"""Asset register imports (plan phase 1.3; dataimport.py, migration 0021). Every file is synthetic, made here
with pyogrio (the same bundled GDAL the importer reads with)."""

from __future__ import annotations

import asyncio
import json
import math
import os
import struct
import time
import uuid
import zipfile
from pathlib import Path

import numpy as np
import psycopg
import pytest
from psycopg.rows import dict_row

from fieldvoice_api import admin, dataimport, jobqueue
from fieldvoice_api.db import Database
from fieldvoice_api.dataimport import Mapping, MappingError

from .conftest import Caller

# A small feeder, all synthetic: a substation, two circuits, spans and poles near Springfield, IL.
FEEDER = [
    # id, type, name, parent, lon, lat
    ("SUB-1", "SUB", "North sub", None, -89.65, 39.80),
    ("CKT-11", "CKT", "Circuit 11", "SUB-1", -89.66, 39.81),
    ("CKT-12", "CKT", "Circuit 12", "SUB-1", -89.64, 39.81),
    ("SPN-1", "SPN", None, "CKT-11", -89.661, 39.811),
    ("P-1001", "PL", None, "SPN-1", -89.662, 39.812),
    ("P-1002", "PL", None, "SPN-1", -89.663, 39.813),
]
TYPES = {"SUB": "substation", "CKT": "circuit", "SPN": "span", "PL": "pole"}
MAPPING = {"external_id": "FACILITYID", "asset_type": "ASSETTYPE", "type_map": TYPES, "name": "NAME",
           "parent": "PARENTID"}


def point_wkb(x: float, y: float) -> bytes:
    return struct.pack("<BIdd", 1, 1, x, y)


def mercator(lon: float, lat: float) -> tuple[float, float]:
    r = 6378137.0
    return r * math.radians(lon), r * math.log(math.tan(math.pi / 4 + math.radians(lat) / 2))


def write_gdal(path: Path, driver: str, rows=FEEDER, crs="EPSG:4326", project=None, layer=None) -> Path:
    from pyogrio import raw

    xy = [project(r[4], r[5]) if project else (r[4], r[5]) for r in rows]
    geoms = np.array([point_wkb(x, y) for x, y in xy], dtype=object)
    cols = [np.array([r[i] or "" for r in rows], dtype=object) for i in range(4)]
    raw.write(str(path), geometry=geoms, field_data=cols, fields=["FACILITYID", "ASSETTYPE", "NAME", "PARENTID"],
              geometry_type="Point", crs=crs, driver=driver, layer=layer)
    return path


def zip_dir(src: Path, out: Path, arc_root: str | None = None) -> Path:
    with zipfile.ZipFile(out, "w") as z:
        for f in sorted(src.rglob("*") if src.is_dir() else [src]):
            if f.is_file():
                z.write(f, f.relative_to(src.parent if arc_root is None else src.parent))
    return out


def make(fmt: str, d: Path) -> Path:
    if fmt == "geojson":
        return write_gdal(d / "feeder.geojson", "GeoJSON")
    if fmt == "gpkg":
        return write_gdal(d / "feeder.gpkg", "GPKG", layer="poles")
    if fmt == "csv":
        lines = ["FACILITYID,ASSETTYPE,NAME,PARENTID,LAT,LON"]
        lines += [f"{i},{t},{n or ''},{p or ''},{y},{x}" for i, t, n, p, x, y in FEEDER]
        (d / "feeder.csv").write_text("\n".join(lines) + "\n")
        return d / "feeder.csv"
    if fmt == "csv-wkt":
        lines = ["FACILITYID,ASSETTYPE,NAME,PARENTID,WKT"]
        lines += [f'{i},{t},{n or ""},{p or ""},"POINT({x} {y})"' for i, t, n, p, x, y in FEEDER]
        (d / "feeder-wkt.csv").write_text("\n".join(lines) + "\n")
        return d / "feeder-wkt.csv"
    if fmt == "shapefile":
        shp = d / "shp"
        shp.mkdir()
        write_gdal(shp / "feeder.shp", "ESRI Shapefile", crs="EPSG:3857", project=mercator)  # projected
        with zipfile.ZipFile(d / "feeder.zip", "w") as z:
            for f in sorted(shp.iterdir()):
                z.write(f, f.name)
        return d / "feeder.zip"
    if fmt == "filegdb":
        write_gdal(d / "feeder.gdb", "OpenFileGDB", layer="poles")
        with zipfile.ZipFile(d / "feeder.gdb.zip", "w") as z:
            for f in sorted((d / "feeder.gdb").iterdir()):
                z.write(f, f"feeder.gdb/{f.name}")
        return d / "feeder.gdb.zip"
    raise AssertionError(fmt)


RUN = uuid.uuid4().hex[:6]  # sources are per run, so a reused test database starts each test empty
MAPPINGS = {"csv": {**MAPPING, "lat": "LAT", "lon": "LON"}, "csv-wkt": {**MAPPING, "wkt": "WKT"}}


@pytest.fixture(scope="module")
def org(pg):
    org_id = admin.seed_org("org-h", "Org H", "kc-org-h", url=pg["migrate"])
    return {"slug": "org-h", "id": uuid.UUID(str(org_id))}


@pytest.fixture
def su(pg):
    with psycopg.connect(pg["super"], autocommit=True, row_factory=dict_row) as conn:
        yield conn


def assets(su, org, source):
    return {r["external_id"]: r for r in su.execute(
        "SELECT a.*, p.external_id AS parent_ext, ST_X(ST_Centroid(a.geom::geometry)) AS lon, ST_Y(ST_Centroid(a.geom::geometry)) AS lat "
        "FROM app.asset a LEFT JOIN app.asset p ON p.org_id = a.org_id AND p.id = a.parent_id "
        "WHERE a.org_id = %s AND a.source = %s", (org["id"], f"{source}_{RUN}"))}


def run(pg, org, path, source, mapping=None, **kw):
    return admin.import_data(org["slug"], "assets", str(path), f"{source}_{RUN}", mapping or MAPPING,
                             url=pg["migrate"], **kw)


@pytest.mark.parametrize("fmt", ["geojson", "csv", "csv-wkt", "shapefile", "filegdb", "gpkg"])
def test_each_format_imports_the_feeder_and_a_second_run_changes_nothing(pg, org, su, tmp_path, fmt):
    source = f"t_{fmt.replace('-', '_')}"
    path = make(fmt, tmp_path)
    out = run(pg, org, path, source, MAPPINGS.get(fmt))
    assert out["counts"] | {} == {"read": 6, "inserted": 6, "updated": 0, "unchanged": 0, "rejected": 0,
                                  "linked": 5, "parent_missing": 0, "retired": 0}, out
    got = assets(su, org, source)
    assert {k: (v["asset_type"], v["parent_ext"]) for k, v in got.items()} == \
        {i: (TYPES[t], p) for i, t, _, p, _, _ in FEEDER}
    for i, _, name, _, x, y in FEEDER:   # the projected shapefile comes back to WGS 84
        assert got[i]["lon"] == pytest.approx(x, abs=1e-7) and got[i]["lat"] == pytest.approx(y, abs=1e-7)
        assert got[i]["name"] == name
    stamps = {k: v["updated_at"] for k, v in got.items()}
    again = run(pg, org, path, source, MAPPINGS.get(fmt))
    assert again["counts"]["unchanged"] == 6 and again["counts"]["inserted"] == again["counts"]["updated"] == 0
    assert again["counts"]["linked"] == 0
    assert {k: v["updated_at"] for k, v in assets(su, org, source).items()} == stamps


def test_rejects_name_the_row_and_the_reason_and_a_dry_run_writes_nothing(pg, org, su, tmp_path):
    path = tmp_path / "messy.csv"
    path.write_text("FACILITYID,ASSETTYPE,NAME,PARENTID,LAT,LON\n"
                    "P-1,PL,,,39.8,-89.6\n"        # fine
                    ",PL,,,39.8,-89.6\n"           # no id
                    "P-1,PL,,,39.8,-89.6\n"        # the same id again
                    "P-3,??,,,39.8,-89.6\n"        # a type nobody mapped
                    "P-4,PL,,,north,-89.6\n"       # not a number
                    "P-5,PL,,,95,-89.6\n"          # off the globe
                    "P-6,PL,,NOPE,39.8,-89.6\n")   # a parent that isn't there: imported, with a warning
    out = run(pg, org, path, "t_messy", MAPPINGS["csv"], dry_run=True)
    assert out["counts"]["rejected"] == 5 and out["counts"]["inserted"] == 2 and out["counts"]["parent_missing"] == 1
    assert [(r["row"], r["reason"].split(" ")[0]) for r in out["rejects"]] == [
        (2, "no"), (3, "the"), (4, "no"), (5, "latitude"), (6, "latitude"), (7, "parent")]
    assert assets(su, org, "t_messy") == {}
    row = su.execute("SELECT status, dry_run, counts FROM app.data_import WHERE id = %s", (out["id"],)).fetchone()
    assert row["status"] == "done" and row["dry_run"] and row["counts"]["inserted"] == 2


def test_a_bad_geometry_is_a_reject_not_a_failed_import(pg, org, su, tmp_path):
    path = tmp_path / "wkt.csv"
    path.write_text('FACILITYID,ASSETTYPE,WKT\nA,PL,"POINT(-89.6 39.8)"\nB,PL,"POINT(-89.6"\n'
                    'C,PL,"LINESTRING(-89.6 39.8, -89.7 39.9)"\nD,PL,\n')
    out = run(pg, org, path, "t_wkt", {"external_id": "FACILITYID", "asset_type": "ASSETTYPE", "type_map": TYPES,
                                       "wkt": "WKT"})
    assert out["counts"]["inserted"] == 3 and [(r["row"], r["external_id"]) for r in out["rejects"]] == [(2, "B")]
    assert assets(su, org, "t_wkt")["D"]["geom"] is None   # no geometry at all is allowed (a circuit, say)


def test_a_changed_row_updates_and_a_full_load_retires_what_is_gone(pg, org, su, tmp_path):
    first = make("csv", tmp_path)
    run(pg, org, first, "t_full", MAPPINGS["csv"])
    changed = tmp_path / "changed.csv"
    lines = first.read_text().splitlines()
    lines = [ln.replace("Circuit 12", "Circuit 12A") for ln in lines if not ln.startswith("P-1002")]
    changed.write_text("\n".join(lines) + "\n")
    out = run(pg, org, changed, "t_full", MAPPINGS["csv"], full=True)
    assert (out["counts"]["updated"], out["counts"]["unchanged"], out["counts"]["retired"]) == (1, 4, 1)
    got = assets(su, org, "t_full")
    assert got["CKT-12"]["name"] == "Circuit 12A" and got["P-1002"]["retired_at"] is not None
    back = run(pg, org, first, "t_full", MAPPINGS["csv"])   # it comes back in a later export
    assert back["counts"]["updated"] == 2 and assets(su, org, "t_full")["P-1002"]["retired_at"] is None


def test_unusable_mappings_and_files_are_refused_before_anything_is_read(pg, org, tmp_path):
    csv = make("csv", tmp_path)
    with pytest.raises(MappingError, match="lat and lon"):
        run(pg, org, csv, "t_bad", MAPPING)
    with pytest.raises(MappingError, match="exactly one of asset_type"):
        run(pg, org, csv, "t_bad", {"external_id": "FACILITYID", "lat": "LAT", "lon": "LON"})
    with pytest.raises(MappingError, match="no column"):
        run(pg, org, csv, "t_bad", {**MAPPINGS["csv"], "lat": "Y"})
    gpkg = write_gdal(tmp_path / "two.gpkg", "GPKG", layer="poles")
    write_gdal(gpkg, "GPKG", layer="spans")
    with pytest.raises(MappingError, match="2 layers"):
        run(pg, org, gpkg, "t_bad")
    assert run(pg, org, gpkg, "t_layer", {**MAPPING, "layer": "spans"})["counts"]["inserted"] == 6
    with pytest.raises(MappingError, match="format"):
        dataimport.detect_format("feeder.xlsx")


def test_imported_assets_are_the_hierarchy_the_fault_query_walks(pg, org, su, tmp_path):
    from fieldvoice_api.assets import OPEN_FAULTS_UNDER_SQL, OPEN_STATUSES
    from fieldvoice_api.db import SET_CTX_SQL

    run(pg, org, make("geojson", tmp_path), "t_tree")
    got = assets(su, org, "t_tree")
    user = su.execute("INSERT INTO app.app_user (org_id, kc_sub, display_name) VALUES (%s, %s, 'H') RETURNING id",
                      (org["id"], f"h-{uuid.uuid4()}")).fetchone()["id"]
    flag = su.execute("INSERT INTO app.hazard_flag (org_id, hazard_type, severity, geom, identified_by, asset_id) "
                      "VALUES (%s, 'pole_down', 'high', 'SRID=4326;POINT(-89.662 39.812)', %s, %s) RETURNING id",
                      (org["id"], user, got["P-1001"]["id"])).fetchone()["id"]
    with psycopg.connect(pg["app"]) as conn, conn.transaction():
        conn.execute(SET_CTX_SQL, (str(org["id"]), str(user), "supervisor", "t"))
        assert [r[0] for r in conn.execute(OPEN_FAULTS_UNDER_SQL, (got["CKT-11"]["id"], OPEN_STATUSES))] == [flag]
        assert conn.execute(OPEN_FAULTS_UNDER_SQL, (got["CKT-12"]["id"], OPEN_STATUSES)).fetchall() == []


# ---- through the API and the import queue ------------------------------------------------------------------

def test_an_admin_uploads_a_file_and_the_import_job_loads_it(client, pg, store, tmp_path):
    admin_ = Caller(client, org="A", roles=("admin",))
    worker = Caller(client, org="A")
    body = {"kind": "assets", "source": f"t_api_{RUN}", "filename": "feeder.geojson", "mapping": MAPPING}
    assert client.post("/api/v1/data-imports", headers=worker.read, json=body).status_code == 403
    r = client.post("/api/v1/data-imports", headers=admin_.read, json={**body, "mapping": {"external_id": "X"}})
    assert (r.status_code, r.json()["code"]) == (422, "invalid_mapping")
    r = client.post("/api/v1/data-imports", headers=admin_.read, json=body)
    assert r.status_code == 201, r.text
    imp = r.json()
    assert (imp["status"], imp["format"]) == ("awaiting_file", "geojson")
    data = make("geojson", tmp_path).read_bytes()
    r = client.put(f"/api/v1/data-imports/{imp['id']}/file", headers={**admin_.read, "Content-Type":
                   "application/geo+json"}, content=data)
    assert r.status_code == 202 and r.json()["status"] == "queued", r.text
    r = client.put(f"/api/v1/data-imports/{imp['id']}/file", headers=admin_.read, content=data)
    assert (r.status_code, r.json()["code"]) == (409, "file_already_sent")
    with psycopg.connect(pg["super"], row_factory=dict_row) as su:
        job = su.execute("SELECT * FROM jobs.procrastinate_jobs WHERE task_name = 'fv:data_import' "
                         "AND args->>'import_id' = %s", (imp["id"],)).fetchone()
        su.execute("DELETE FROM jobs.procrastinate_jobs WHERE id = %s", (job["id"],))  # no worker runs here
        su.commit()
    assert job["queue_name"] == "import" and job["status"] == "todo"

    async def work():
        db = Database(pg["app"])
        await db.open()
        jobqueue.bind(jobqueue.Resources(db, store))
        try:
            await dataimport.data_import(**job["args"])
            await dataimport.data_import(**job["args"])   # redelivered: it's done, nothing happens
        finally:
            jobqueue.bind(None)
            await db.close()

    asyncio.run(work())
    done = client.get(f"/api/v1/data-imports/{imp['id']}", headers=admin_.read).json()
    assert done["status"] == "done" and done["counts"]["inserted"] == 6, done
    assert done["sha256"] and done["size"] == len(data)
    listed = client.get("/api/v1/data-imports", headers=admin_.read).json()["imports"]
    assert imp["id"] in [i["id"] for i in listed]
    other = Caller(client, org="B", roles=("admin",))
    assert client.get(f"/api/v1/data-imports/{imp['id']}", headers=other.read).status_code == 404


def test_an_upload_over_the_limit_is_refused(client):
    admin_ = Caller(client, org="A", roles=("admin",))
    imp = client.post("/api/v1/data-imports", headers=admin_.read, json={
        "kind": "assets", "source": "gis", "filename": "big.csv",
        "mapping": {**MAPPINGS["csv"]}}).json()
    cap = client.app.state.settings.import_max_bytes
    client.app.state.settings.import_max_bytes = 10
    try:
        r = client.put(f"/api/v1/data-imports/{imp['id']}/file", headers=admin_.read, content=b"x" * 11)
    finally:
        client.app.state.settings.import_max_bytes = cap
    assert (r.status_code, r.json()["code"]) == (413, "too_large")


# ---- measurement M (plan 1.3): 100 000 assets under 10 minutes ---------------------------------------------

@pytest.mark.skipif(not os.environ.get("FV_MEASURE"), reason="a measurement: FV_MEASURE=1 to run it")
def test_measure_a_100k_asset_import(pg, org, tmp_path):
    n = 100_000
    path = tmp_path / "100k.csv"
    with path.open("w") as f:
        f.write("FACILITYID,ASSETTYPE,NAME,PARENTID,LAT,LON,HEIGHT_FT,CLASS\n")
        f.write("CKT-0,CKT,Circuit 0,,39.8,-89.6,,\n")
        for i in range(1, n):
            f.write(f"P-{i},PL,,CKT-0,{39 + (i % 1000) / 1000},{-90 + (i // 1000) / 1000},40,3\n")
    t = time.monotonic()
    out = run(pg, org, path, "t_100k", MAPPINGS["csv"])
    first = time.monotonic() - t
    t = time.monotonic()
    again = run(pg, org, path, "t_100k", MAPPINGS["csv"])
    second = time.monotonic() - t
    assert out["counts"]["inserted"] == n and again["counts"]["unchanged"] == n
    print(json.dumps({"assets": n, "first_import_s": round(first, 1), "reimport_s": round(second, 1)}))
    assert first < 600
