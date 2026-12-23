"""Aerial imagery layers (Rscribe T7.31): served read-only from FV_IMAGERY_DIR, listed in /imagery and /layers."""

from __future__ import annotations

import json
import struct

from fastapi.testclient import TestClient

from fieldvoice_api.auth import StaticKeySource
from fieldvoice_api.main import create_app

from .conftest import Caller, jwks, make_settings
from .test_operations import org_w  # noqa: F401  (fixture)
from .test_reports import conforms


def pmtiles(minzoom=12, maxzoom=18, bounds=(-96.84, 37.72, -96.79, 37.75), tile_type=4) -> bytes:
    head = b"PMTiles" + bytes([3]) + struct.pack("<QQQQQQQQQQQ", 127, 1041, 1168, 115, 1283, 0, 1283, 97110,
                                                   1203, 343, 282)
    head += bytes([1, 2, 1, tile_type, minzoom, maxzoom])
    head += struct.pack("<iiii", *(round(v * 1e7) for v in bounds)) + bytes([minzoom]) + b"\0" * 8
    return head + bytes(range(256)) * 4


def layer(root, name, captured, *, title=None, body=None, meta_id=None, tiles=1203):
    d = root / name
    d.mkdir(parents=True)
    (d / "imagery.pmtiles").write_bytes(body if body is not None else pmtiles())
    (d / "meta.json").write_text(json.dumps({
        "id": meta_id or name, "method": "import", "title": title, "captured": captured,
        "captured_from": captured, "attribution": "USDA FSA NAIP", "tiles": tiles,
        "sources": [{"name": "m_1_20220707.tif", "sha256": "0" * 64}]}))


def test_imagery_layers_are_local_files_newest_capture_first(pg, store, pushes, org_w, tmp_path):  # noqa: F811
    root = tmp_path / "imagery"
    layer(root, "img-20261201T000000Z", "2022-07-07", title="NAIP 2022")
    layer(root, "img-20261222T000000Z", "2026-12-21", title="After the storm")
    layer(root, "img-20261223T000000Z", None)                                  # fetched, date unknown: last
    layer(root, "img-20261224T000000Z", "2026-12-22", body=b"PMTiles\x03 half-copied")
    layer(root, "img-20261225T000000Z", "2026-12-22", meta_id="img-20261201T000000Z")
    layer(root, "not-a-layer", "2026-12-23")
    (root / "img-20261226T000000Z").mkdir()
    (root / "img-20261226T000000Z" / "imagery.pmtiles").write_bytes(pmtiles())  # no meta.json yet

    app = create_app(make_settings(pg, imagery_dir=str(root)), store=store, keys=StaticKeySource(jwks()), push=pushes)
    with TestClient(app) as c:
        worker = Caller(c, "W")
        body = c.get("/api/v1/imagery", headers=worker.read).json()
        conforms(body, "ImageryLayers")
        assert [x["id"] for x in body["layers"]] == ["img-20261222T000000Z", "img-20261201T000000Z",
                                                     "img-20261223T000000Z"]
        first = body["layers"][0]
        assert (first["title"], first["attribution"], first["tile_type"], first["minzoom"], first["maxzoom"]) == \
            ("After the storm", "USDA FSA NAIP", "webp", 12, 18)
        assert first["bounds"] == [-96.84, 37.72, -96.79, 37.75] and first["tiles"] == 1203
        assert body["layers"][2]["title"] == "img-20261223T000000Z" and "sources" not in first

        newest = c.get("/api/v1/imagery.pmtiles", headers={**worker.read, "Range": "bytes=0-6"})
        assert (newest.status_code, newest.content) == (206, b"PMTiles")
        one = c.get(first["href"].removeprefix("/api/v1").join(["/api/v1", ""]), headers=worker.read)
        assert one.status_code == 200 and one.headers["content-type"] == "application/vnd.pmtiles"
        assert one.content == (root / "img-20261222T000000Z" / "imagery.pmtiles").read_bytes()
        for bad in ("img-20261224T000000Z", "img-20261226T000000Z", "img-20990101T000000Z", "..%2Fsecret",
                    "not-a-layer"):
            assert c.get(f"/api/v1/imagery/{bad}.pmtiles", headers=worker.read).status_code == 404, bad
        assert c.get("/api/v1/imagery").status_code == 401
        assert c.get("/api/v1/imagery.pmtiles").status_code == 401

        listed = {x["id"]: x for x in c.get("/api/v1/layers", headers=worker.read).json()["layers"]}
        conforms({"layers": list(listed.values())}, "LayerCatalogue")
        storm = listed["img-20261222T000000Z"]
        assert (storm["group"], storm["kind"], storm["href"], storm["captured"], storm["count"]) == \
            ("imagery", "raster", "/api/v1/imagery/img-20261222T000000Z.pmtiles", "2026-12-21", 1203)
        assert storm["sources"] == [{"source": "import", "as_of": "2026-12-21", "count": 1203}]


def test_no_imagery_is_an_empty_list_and_a_404(pg, store, pushes, org_w, tmp_path):  # noqa: F811
    for root in (None, str(tmp_path / "missing")):
        app = create_app(make_settings(pg, imagery_dir=root), store=store, keys=StaticKeySource(jwks()), push=pushes)
        with TestClient(app) as c:
            worker = Caller(c, "W")
            assert c.get("/api/v1/imagery", headers=worker.read).json() == {"layers": []}
            r = c.get("/api/v1/imagery.pmtiles", headers=worker.read)
            assert (r.status_code, r.json()["code"]) == (404, "no_imagery")
            assert c.get("/api/v1/imagery/img-20261222T000000Z.pmtiles", headers=worker.read).status_code == 404
