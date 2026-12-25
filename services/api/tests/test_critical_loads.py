"""Customer counts, critical loads and signed data packs (plan phase 1.5). All data here is synthetic."""

from __future__ import annotations

import asyncio
import json
import uuid
import zipfile

import psycopg
import pytest
from psycopg.rows import dict_row

from fieldvoice_api import admin, datapack, dataimport, jobqueue
from fieldvoice_api.datapack import PackError
from fieldvoice_api.db import Database

from .conftest import Caller
from .test_dataimport import MAPPING, make

RUN = uuid.uuid4().hex[:6]


@pytest.fixture(scope="module")
def feeder(pg, client, tmp_path_factory):
    """The synthetic feeder of test_dataimport in org A, by asset external id → asset id."""
    source = f"gis_{RUN}"
    admin.import_data("org-a", "assets", str(make("geojson", tmp_path_factory.mktemp("feeder"))), source, MAPPING,
                      url=pg["migrate"])
    worker = Caller(client, org="A")
    fc = client.get("/api/v1/assets", headers=worker.read, params={"source": source}).json()
    return {"source": source, "ids": {f["properties"]["external_id"]: f["id"] for f in fc["features"]}}


def counts_csv(path, rows):
    path.write_text("CIRCUIT,CUSTOMERS,AS_OF\n" + "".join(f"{a},{b},{c}\n" for a, b, c in rows))
    return path


def test_customer_counts_attach_to_circuits_and_reach_field_workers(pg, client, feeder, tmp_path):
    m = {"external_id": "CIRCUIT", "customers": "CUSTOMERS", "as_of": "AS_OF", "asset_source": feeder["source"]}
    path = counts_csv(tmp_path / "cis.csv", [("CKT-11", '"1,200"', "2026-12-01"), ("CKT-12", 800, "2026-12-01"),
                                             ("TX-404", 30, "2026-12-01"), ("CKT-11", 5, "2026-12-01"),
                                             ("SPN-1", "many", "2026-12-01"), ("P-1001", 1, "")])
    out = admin.import_data("org-a", "customer_counts", str(path), f"cis_{RUN}", m, url=pg["migrate"])
    assert (out["counts"]["inserted"], out["counts"]["rejected"]) == (2, 4), out
    assert [(r["row"], r["reason"].split(" ")[0]) for r in out["rejects"]] == [
        (4, "the"), (5, "customers"), (6, "no"), (3, "no")]   # the unknown asset is found in the database last
    again = admin.import_data("org-a", "customer_counts", str(path), f"cis_{RUN}", m, url=pg["migrate"])
    assert again["counts"]["unchanged"] == 2 and again["counts"]["inserted"] == again["counts"]["updated"] == 0
    worker = Caller(client, org="A")
    ckt = client.get(f"/api/v1/assets/{feeder['ids']['CKT-11']}", headers=worker.read).json()
    assert ckt["customers"]["count"] == 1200 and ckt["customers"]["source"] == f"cis_{RUN}"
    sub = client.get(f"/api/v1/assets/{feeder['ids']['SUB-1']}", headers=worker.read).json()
    assert sub["customers"] is None and sub["customers_below"] == 2000
    smaller = counts_csv(tmp_path / "cis2.csv", [("CKT-11", 1100, "2026-12-15")])
    out = admin.import_data("org-a", "customer_counts", str(smaller), f"cis_{RUN}", m, full=True, url=pg["migrate"])
    assert (out["counts"]["updated"], out["counts"]["removed"]) == (1, 1)


LOADS = ("ID,NAME,CATEGORY,RESTRICTED,FEEDER,LAT,LON\n"
         "H-1,Memorial Hospital,hospital,,CKT-11,39.811,-89.661\n"
         "W-1,East Water Treatment,water,no,CKT-12,39.812,-89.641\n"
         "R-1,Home oxygen (synthetic),residential_medical,yes,P-1001,39.813,-89.662\n"
         "R-2,No location,residential_medical,yes,,,\n"
         "F-1,Fire Station 3,fire,,NOPE,39.80,-89.65\n")


def test_critical_loads_from_the_utility_hide_premises_from_field_workers(pg, client, feeder, tmp_path):
    path = tmp_path / "critical.csv"
    path.write_text(LOADS)
    m = {"external_id": "ID", "name": "NAME", "category": "CATEGORY", "restricted": "RESTRICTED", "asset": "FEEDER",
         "asset_source": feeder["source"], "source_date_value": "2026-11-30", "lat": "LAT", "lon": "LON"}
    out = admin.import_data("org-a", "critical_loads", str(path), f"utility_{RUN}", m, url=pg["migrate"])
    c = out["counts"]
    assert (c["inserted"], c["rejected"], c["restricted"], c["asset_missing"]) == (4, 1, 1, 1), out
    box = {"bbox": "-89.70,39.79,-89.60,39.82"}

    def names(roles):
        fc = client.get("/api/v1/critical-loads", headers=Caller(client, org="A", roles=roles).read, params=box).json()
        return {f["properties"]["name"]: f["properties"] for f in fc["features"]
                if f["properties"]["source"] == f"utility_{RUN}"}

    field = names(("field_worker",))
    assert set(field) == {"Memorial Hospital", "East Water Treatment", "Fire Station 3"}
    assert field["Memorial Hospital"]["source_date"] == "2026-11-30" and field["Memorial Hospital"]["asset_id"]
    for roles in (("supervisor",), ("admin",), ("auditor",)):
        seen = names(roles)
        assert seen["Home oxygen (synthetic)"]["restricted"] is True, roles
    # Field workers still get the count on the circuit that feeds the premises: counts, not premises.


# ---- data packs ---------------------------------------------------------------------------------------------

def pack_data(*facilities) -> bytes:
    return json.dumps({"type": "FeatureCollection", "features": [
        {"type": "Feature", "geometry": {"type": "Point", "coordinates": [x, y]},
         "properties": {"id": i, "name": n, "category": c}} for i, n, c, x, y in facilities]}).encode()


@pytest.fixture(scope="module")
def vendor(tmp_path_factory):
    d = tmp_path_factory.mktemp("vendor")
    made = admin.config_keygen(str(d / "pack.pem"))
    (d / "keys.json").write_text(json.dumps({"keys": [made["jwk"]]}))
    return {"pem": d / "pack.pem", "keys": str(d / "keys.json"), "dir": d}


META = {"title": "Public critical facilities, Illinois (synthetic)", "source": "Synthetic test data",
        "licence": "public domain"}


def build(vendor, name, version, data, pack=None):
    out = vendor["dir"] / f"{name}.fvpack.zip"
    datapack.build(vendor["pem"], out, pack=pack or f"public_{RUN}", version=version, source_date="2026-11-01",
                   data=data, **META)
    return out


def test_a_signed_pack_imports_and_a_newer_version_replaces_it(pg, client, vendor):
    v1 = build(vendor, "v1", "2026.11", pack_data(("hosp-1", "St. Example Hospital", "hospital", -89.65, 39.80),
                                                  ("pris-1", "Example Correctional", "prison", -89.60, 39.85)))
    out = admin.datapack_import("org-a", str(v1), vendor["keys"], url=pg["migrate"])
    assert out["counts"]["inserted"] == 2
    worker = Caller(client, org="A")
    fc = client.get("/api/v1/critical-loads", headers=worker.read, params={"category": "prison"}).json()
    mine = [f for f in fc["features"] if f["properties"]["source"] == f"public_{RUN}"]
    assert len(mine) == 1 and mine[0]["properties"]["pack"] == {"pack": f"public_{RUN}", "version": "2026.11",
                                                                "title": META["title"], "source": META["source"],
                                                                "licence": "public domain"}
    assert mine[0]["properties"]["source_date"] == "2026-11-01"
    v2 = build(vendor, "v2", "2026.12", pack_data(("hosp-1", "St. Example Hospital", "hospital", -89.65, 39.80)))
    out = admin.datapack_import("org-a", str(v2), vendor["keys"], url=pg["migrate"])
    assert (out["counts"]["unchanged"], out["counts"]["removed"]) == (1, 1)


def test_a_tampered_or_foreign_pack_is_refused_before_anything_is_read(pg, vendor, tmp_path):
    good = build(vendor, "good", "1", pack_data(("x", "X", "hospital", -89.6, 39.8)))
    bad = tmp_path / "bad.fvpack.zip"
    with zipfile.ZipFile(good) as z, zipfile.ZipFile(bad, "w") as out:
        out.writestr("manifest.jws", z.read("manifest.jws"))
        out.writestr("data.geojson", pack_data(("x", "X", "hospital", -89.6, 39.8), ("y", "Y", "prison", 0, 0)))
    with pytest.raises(PackError, match="doesn't match"):
        admin.datapack_import("org-a", str(bad), vendor["keys"], url=pg["migrate"])
    stranger = admin.config_keygen(str(tmp_path / "stranger.pem"))
    (tmp_path / "theirs.json").write_text(json.dumps({"keys": [stranger["jwk"]]}))
    with pytest.raises(PackError, match="doesn't trust"):
        admin.datapack_import("org-a", str(good), str(tmp_path / "theirs.json"), url=pg["migrate"])
    with pytest.raises(PackError, match="no data-pack keys"):
        admin.datapack_import("org-a", str(good), "", url=pg["migrate"])
    with zipfile.ZipFile(good) as z, zipfile.ZipFile(tmp_path / "extra.fvpack.zip", "w") as out:
        for n in z.namelist():
            out.writestr(n, z.read(n))
        out.writestr("payload.sh", b"#!/bin/sh\n")
    with pytest.raises(PackError, match="nothing else"):
        admin.datapack_import("org-a", str(tmp_path / "extra.fvpack.zip"), vendor["keys"], url=pg["migrate"])


def test_an_uploaded_pack_is_verified_by_the_import_job(pg, client, store, vendor):
    data = build(vendor, "api", "1", pack_data(("hosp-9", "Upload Hospital", "hospital", -89.7, 39.7)),
                 pack=f"api_{RUN}").read_bytes()
    admin_ = Caller(client, org="A", roles=("admin",))
    imp = client.post("/api/v1/data-imports", headers=admin_.read, json={
        "kind": "critical_loads", "source": f"api_{RUN}", "filename": "il.fvpack.zip"}).json()
    assert imp["format"] == "datapack", imp
    assert client.put(f"/api/v1/data-imports/{imp['id']}/file", headers=admin_.read, content=data).status_code == 202
    wrong = client.post("/api/v1/data-imports", headers=admin_.read, json={
        "kind": "critical_loads", "source": "another_pack", "filename": "il.fvpack.zip"}).json()
    client.put(f"/api/v1/data-imports/{wrong['id']}/file", headers=admin_.read, content=data)

    async def work():
        db = Database(pg["app"])
        await db.open()
        settings = client.app.state.settings.model_copy(update={"datapack_keys_file": vendor["keys"]})
        jobqueue.bind(jobqueue.Resources(db, store, settings))
        try:
            await dataimport.data_import(org_id=str(pg["orgs"]["A"]), import_id=imp["id"])
            await dataimport.data_import(org_id=str(pg["orgs"]["A"]), import_id=wrong["id"])
        finally:
            jobqueue.bind(None)
            await db.close()

    asyncio.run(work())
    done = client.get(f"/api/v1/data-imports/{imp['id']}", headers=admin_.read).json()
    assert done["status"] == "done" and done["counts"]["inserted"] == 1, done
    failed = client.get(f"/api/v1/data-imports/{wrong['id']}", headers=admin_.read).json()
    assert failed["status"] == "failed" and "not 'another_pack'" in failed["error"], failed
    with psycopg.connect(pg["super"], row_factory=dict_row, autocommit=True) as su:
        su.execute("DELETE FROM jobs.procrastinate_jobs WHERE args->>'import_id' = ANY (%s)", ([imp["id"], wrong["id"]],))
