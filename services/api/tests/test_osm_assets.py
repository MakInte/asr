"""The OSM seed (plan 1.4) and the asset read API (assets.py). The extract is synthetic, written as PBF (the
format Geofabrik publishes) by tests/osm_pbf.py."""

from __future__ import annotations

import random

import psycopg
import pytest
from psycopg.rows import dict_row

from fieldvoice_api import admin
from fieldvoice_api.dataimport import MappingError

from .conftest import Caller
from .osm_pbf import write_pbf

BASE = random.randrange(10**9, 2 * 10**9)  # ids per run, so a reused test database sees new features


def extract(path, base=BASE):
    """A substation, a distribution line on two poles, a transmission tower, and things that aren't grid."""
    n = lambda i: base + i  # noqa: E731
    nodes = [(n(1), -89.650, 39.800, {}), (n(2), -89.640, 39.800, {}), (n(3), -89.640, 39.810, {}),
             (n(4), -89.650, 39.810, {}),
             (n(10), -89.660, 39.820, {"power": "pole", "ref": "P-77"}),
             (n(11), -89.660, 39.830, {"power": "pole"}),
             (n(12), -89.700, 39.900, {"power": "tower", "operator": "Example Transmission", "voltage": "138000"}),
             (n(13), -89.661, 39.821, {"power": "generator", "generator:source": "solar"}),
             (n(14), -89.662, 39.822, {"amenity": "cafe", "name": "Not an asset"})]
    ways = [(n(100), [n(1), n(2), n(3), n(4), n(1)], {"power": "substation", "name": "North",
                                                      "voltage": "69000;12470", "operator": "Example Co-op"}),
            (n(101), [n(10), n(11)], {"power": "minor_line", "voltage": "12470"}),
            (n(102), [n(11), n(14)], {"highway": "residential"})]
    write_pbf(path, nodes, ways)
    return path


def osm_assets(pg, slug):
    with psycopg.connect(pg["super"], row_factory=dict_row) as su:
        return {r["external_id"]: r for r in su.execute(
            "SELECT a.*, ST_GeometryType(a.geom::geometry) AS gtype FROM app.asset a JOIN app.org o "
            "ON o.id = a.org_id WHERE o.slug = %s AND a.source = 'osm' AND a.external_id = ANY (%s)",
            (slug, [f"{k}/{BASE + i}" for k in ("node", "way", "relation") for i in range(200)]))}


@pytest.fixture(scope="module")
def seeded(pg, tmp_path_factory):
    admin.seed_org("org-i", "Org I", "kc-org-i", url=pg["migrate"])
    path = extract(tmp_path_factory.mktemp("osm") / "illinois-latest.osm.pbf")
    first = admin.import_data("org-i", "assets", str(path), "osm", None, url=pg["migrate"])
    again = admin.import_data("org-i", "assets", str(path), "osm", None, url=pg["migrate"])
    admin.import_data("org-a", "assets", str(path), "osm", None, url=pg["migrate"])  # for the API tests
    return {"path": path, "first": first, "again": again}


def test_power_features_become_osm_assets_and_nothing_else_does(pg, seeded):
    assert seeded["first"]["counts"]["inserted"] == 5 and seeded["first"]["counts"]["rejected"] == 0
    got = osm_assets(pg, "org-i")
    assert {k: (v["asset_type"], v["gtype"]) for k, v in got.items()} == {
        f"way/{BASE + 100}": ("substation", "ST_MultiPolygon"),
        f"way/{BASE + 101}": ("minor_line", "ST_LineString"),
        f"node/{BASE + 10}": ("pole", "ST_Point"), f"node/{BASE + 11}": ("pole", "ST_Point"),
        f"node/{BASE + 12}": ("tower", "ST_Point")}
    sub = got[f"way/{BASE + 100}"]
    assert sub["name"] == "North" and sub["attributes"] == {"voltage": "69000;12470", "operator": "Example Co-op"}
    assert got[f"node/{BASE + 10}"]["attributes"] == {"ref": "P-77"}


def test_reseeding_from_the_same_extract_changes_nothing(seeded):
    c = seeded["again"]["counts"]
    assert (c["inserted"], c["updated"], c["unchanged"]) == (0, 0, 5)


def test_an_osm_extract_has_a_fixed_mapping_and_source(pg, seeded):
    with pytest.raises(MappingError, match="source `osm`"):
        admin.import_data("org-i", "assets", str(seeded["path"]), "gis", None, url=pg["migrate"])
    with pytest.raises(MappingError, match="fixed mapping"):
        admin.import_data("org-i", "assets", str(seeded["path"]), "osm", {"external_id": "ref",
                          "asset_type_value": "pole"}, url=pg["migrate"])


def test_the_api_labels_osm_assets_and_shows_how_much_of_the_register_they_are(client, seeded):
    worker = Caller(client, org="A")
    cov = client.get("/api/v1/assets/coverage", headers=worker.read).json()
    osm = next(s for s in cov["sources"] if s["source"] == "osm")
    assert osm["attribution"] == "© OpenStreetMap contributors, ODbL 1.0"
    assert osm["by_type"]["pole"] >= 2 and 0 < osm["share"] <= 1 and len(osm["bbox"]) == 4
    r = client.get("/api/v1/assets", headers=worker.read,
                   params={"source": "osm", "type": "pole", "bbox": "-89.67,39.81,-89.65,39.84"})
    fc = r.json()
    mine = [f for f in fc["features"] if f["properties"]["external_id"] in (f"node/{BASE + 10}", f"node/{BASE + 11}")]
    assert len(mine) == 2 and fc["attributions"] == ["© OpenStreetMap contributors, ODbL 1.0"]
    assert mine[0]["geometry"]["type"] == "Point" and mine[0]["properties"]["attribution"]
    assert client.get("/api/v1/assets", headers=worker.read, params={"bbox": "1,2,3"}).status_code == 400


def test_assets_page_in_id_order(client, seeded):
    worker = Caller(client, org="A")
    seen, after = [], None
    while True:
        params = {"source": "osm", "limit": 2} | ({"after": after} if after else {})
        page = client.get("/api/v1/assets", headers=worker.read, params=params).json()
        seen += [f["id"] for f in page["features"]]
        if not (after := page["next"]):
            break
    assert seen == sorted(seen) and len(seen) == len(set(seen)) >= 5


def test_one_asset_its_parent_children_and_open_faults(client, pg, tmp_path):
    from .test_dataimport import FEEDER, MAPPING, make

    run = f"t_api_tree_{BASE % 10**6}"
    admin.import_data("org-a", "assets", str(make("geojson", tmp_path)), run, MAPPING, url=pg["migrate"])
    worker = Caller(client, org="A")
    ids = {f["properties"]["external_id"]: f["id"] for f in client.get(
        "/api/v1/assets", headers=worker.read, params={"source": run}).json()["features"]}
    assert set(ids) == {row[0] for row in FEEDER}
    ckt = client.get(f"/api/v1/assets/{ids['CKT-11']}", headers=worker.read).json()
    assert ckt["parent"]["external_id"] == "SUB-1" and ckt["children"] == 1
    assert ckt["properties"]["attribution"] is None   # the utility's own data
    r = client.post("/api/v1/hazard-flags", headers=worker.read, json={
        "hazard_type": "pole_down", "severity": "high", "confirm_new": True,
        "point": {"type": "Point", "coordinates": [-89.662, 39.812]}})
    assert r.status_code == 201, r.text
    with psycopg.connect(pg["super"], autocommit=True) as su:   # the verifier links faults to assets (2.3)
        su.execute("UPDATE app.hazard_flag SET asset_id = %s WHERE id = %s", (ids["P-1001"], r.json()["id"]))
    faults = client.get(f"/api/v1/assets/{ids['CKT-11']}/faults", headers=worker.read).json()["faults"]
    assert [(f["id"], f["depth"]) for f in faults] == [(r.json()["id"], 2)]
    assert client.get(f"/api/v1/assets/{ids['CKT-12']}/faults", headers=worker.read).json() == {"faults": []}
    other = Caller(client, org="B")
    assert client.get(f"/api/v1/assets/{ids['CKT-11']}", headers=other.read).status_code == 404
    assert client.get("/api/v1/assets/not-an-id", headers=worker.read).status_code == 404


def test_an_admin_can_upload_an_extract_without_a_mapping(client):
    admin_ = Caller(client, org="A", roles=("admin",))
    r = client.post("/api/v1/data-imports", headers=admin_.read,
                    json={"kind": "assets", "source": "osm", "filename": "illinois-latest.osm.pbf"})
    assert r.status_code == 201 and r.json()["format"] == "osm", r.text
    assert r.json()["mapping"] == {"external_id": "osm_id", "asset_type": "power", "name": "name"}
    r = client.post("/api/v1/data-imports", headers=admin_.read,
                    json={"kind": "assets", "source": "gis", "filename": "a.csv"})
    assert (r.status_code, r.json()["code"]) == (422, "invalid_mapping")
