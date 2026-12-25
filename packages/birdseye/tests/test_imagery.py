"""`birdseye imagery` (Rscribe T7.31) against a temporary root, a fake docker and a fake tile server. The real
GDAL and go-pmtiles build was run by hand (imagery.py's docstring); this checks the script it writes, the
publish and failure paths, the USGS fetch's resume and limits, and the catalogue."""

from __future__ import annotations

import io
import json
import sqlite3
import struct
import urllib.error
from datetime import UTC, date, datetime
from pathlib import Path

import pytest

from birdseye import cli, imagery
from birdseye.host import Layout, OpError

NOW = datetime(2026, 12, 23, 14, 23, 0, tzinfo=UTC)
UTM14 = 'PROJCRS["NAD83 / UTM zone 14N"]'
UTM15 = 'PROJCRS["NAD83 / UTM zone 15N"]'


def pmtiles_bytes(minzoom=12, maxzoom=18, bounds=(-96.84, 37.72, -96.79, 37.75), tiles=1203, tile_type=4) -> bytes:
    head = b"PMTiles" + bytes([3]) + struct.pack("<QQQQQQQQQQQ", 127, 1041, 1168, 115, 1283, 0, 1283, 97110,
                                                   tiles, 343, 282)
    head += bytes([1, 2, 1, tile_type, minzoom, maxzoom])
    head += struct.pack("<iiii", *(round(v * 1e7) for v in bounds)) + bytes([minzoom])
    head += struct.pack("<ii", round(sum(bounds[::2]) / 2 * 1e7), round(sum(bounds[1::2]) / 2 * 1e7))
    assert len(head) == 127
    return head + b"\0" * 64


def tif(path: Path, data: bytes = b"") -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(b"II*\0" + data + b"\0" * 64)
    return path


def gdalinfo(crs: str | None = UTM14, bands: int = 4, kind: str = "Byte") -> dict:
    return {"size": [4000, 4000], "coordinateSystem": {"wkt": crs} if crs else {},
            "bands": [{"band": i + 1, "type": kind} for i in range(bands)]}


class FakeDocker:
    """The three docker runs: gdalinfo per file, the GDAL build, go-pmtiles convert."""

    def __init__(self, infos: dict[str, dict], build_code: int = 0, convert_tiles: int = 1203):
        self.infos, self.build_code, self.convert_tiles, self.calls, self.script = infos, build_code, convert_tiles, [], ""

    def run(self, args, *, check=True, interactive=False, timeout=3600):
        self.calls.append(args)
        mounts = {v.split(":")[1]: Path(v.split(":")[0]) for v in
                  (args[i + 1] for i, a in enumerate(args) if a == "-v")}
        work = mounts["/work"]
        if "convert" in args:
            assert (work / "out.mbtiles").is_file()
            (work / "imagery.pmtiles").write_bytes(pmtiles_bytes(tiles=self.convert_tiles))
            return 0, "converted\n"
        script = args[-1]
        if "gdalinfo" in script:
            rels = (work / "files.txt").read_text().splitlines()
            return 0, "".join(json.dumps(self.infos.get(r, {"unreadable": True})) + "\n@@END@@\n" for r in rels)
        self.script = (work / "build.sh").read_text()
        (work / "build.log").write_text("killed\n" if self.build_code else "0...10...100 - done.\n")
        if not self.build_code:
            (work / "out.mbtiles").write_bytes(b"SQLite format 3\0")
        return self.build_code, ""


@pytest.fixture
def layout(tmp_path):
    return Layout(tmp_path / "root")


@pytest.fixture
def naip(tmp_path):
    src = tmp_path / "naip"
    tif(src / "m_3909602_ne_14_060_20220707.tif", b"a")
    tif(src / "m_3909602_nw_14_060_20220709_20221014.tif", b"b")
    tif(src / "east" / "o'brien_15_20220711.TIF", b"c")
    (src / "readme.txt").write_text("not imagery")
    return src


def infos_for(src: Path, **override) -> dict:
    out = {"m_3909602_ne_14_060_20220707.tif": gdalinfo(), "m_3909602_nw_14_060_20220709_20221014.tif": gdalinfo(),
           "east/o'brien_15_20220711.TIF": gdalinfo(UTM15, bands=1)}
    out.update(override)
    return out


# ---- pieces ----

def test_the_pmtiles_header(tmp_path):
    p = tmp_path / "a.pmtiles"
    p.write_bytes(pmtiles_bytes())
    h = imagery.pmtiles_header(p)
    assert (h["tile_type"], h["minzoom"], h["maxzoom"], h["tiles"]) == ("webp", 12, 18, 1203)
    assert h["bounds"] == pytest.approx([-96.84, 37.72, -96.79, 37.75])
    for bad in (b"PMTiles\x02" + b"\0" * 119, b"SQLite format 3\0" * 8, b"PMTiles\x03"):
        p.write_bytes(bad)
        with pytest.raises(ValueError):
            imagery.pmtiles_header(p)


def test_capture_dates_bboxes_and_sources(tmp_path, naip):
    assert imagery.capture_dates(["m_1_20220707.tif", "x_20220711_20221014.tiff"]) == (date(2022, 7, 7),
                                                                                       date(2022, 7, 11))
    assert imagery.capture_dates(["m_1_20220707.tif", "flight3.tif"]) is None
    assert imagery.capture_dates(["m_1_20221307.tif"]) is None        # no 13th month
    assert imagery.parse_bbox("-97.2,32.6,-96.5,33.1") == (-97.2, 32.6, -96.5, 33.1)
    for bad in ("-97,33,-98,34", "1,2,3", "a,b,c,d", "-97,86,-96,87"):
        with pytest.raises(OpError):
            imagery.parse_bbox(bad)
    with pytest.raises(OpError):
        imagery.parse_date("7/7/2022")
    assert [p.name for p in imagery.sources(naip)] == ["o'brien_15_20220711.TIF", "m_3909602_ne_14_060_20220707.tif",
                                                       "m_3909602_nw_14_060_20220709_20221014.tif"]
    (tmp_path / "fake.tif").write_bytes(b"\x89PNG\r\n\x1a\n")
    with pytest.raises(OpError, match="not a TIFF"):
        imagery.sources(tmp_path / "fake.tif")
    (tmp_path / "empty").mkdir()
    with pytest.raises(OpError, match="no .tif"):
        imagery.sources(tmp_path / "empty")


def test_tile_ranges():
    assert imagery.tile_range((-180, -85, 180, 85), 0) == (0, 0, 0, 0)
    assert imagery.tile_range((-180, -85, 180, 85), 2) == (0, 0, 3, 3)
    x0, y0, x1, y1 = imagery.tile_range((-96.9, 32.7, -96.7, 32.9), 16)
    assert (x1 - x0 + 1, y1 - y0 + 1) == (38, 44)
    assert imagery.tiles_in((-96.9, 32.7, -96.7, 32.9), 16, 16) == 38 * 44


# ---- import ----

def test_import_builds_one_dated_layer_per_coordinate_system_mosaic(layout, naip):
    docker = FakeDocker(infos_for(naip))
    said = []
    meta = imagery.import_dir(layout, docker, naip, attribution=" USDA FSA NAIP ", bbox=(-97, 37, -96, 38),
                              max_zoom=17, now=NOW, say=said.append)
    root = layout.srv / "imagery"
    assert meta["id"] == "img-20261223T142300Z" and (root / meta["id"] / "imagery.pmtiles").is_file()
    assert sorted(p.name for p in (root / meta["id"]).iterdir()) == ["build.log", "imagery.pmtiles", "meta.json"]
    assert not list(root.glob(".build-*"))
    assert json.loads((root / meta["id"] / "meta.json").read_text()) == meta
    assert (meta["captured"], meta["captured_from"], meta["title"]) == ("2022-07-11", "2022-07-07",
                                                                        "Aerial imagery 2022-07-11")
    assert (meta["attribution"], meta["tile_type"], meta["minzoom"], meta["maxzoom"]) == ("USDA FSA NAIP", "webp", 12, 18)
    assert [s["name"] for s in meta["sources"]] == ["east/o'brien_15_20220711.TIF", "m_3909602_ne_14_060_20220707.tif",
                                                    "m_3909602_nw_14_060_20220709_20221014.tif"]
    assert all(len(s["sha256"]) == 64 for s in meta["sources"]) and meta["bbox"] == [-97, 37, -96, 38]

    script = docker.script
    assert "'/src/east/o'\\''brien_15_20220711.TIF'" in script                  # quoted for sh
    assert "-b 1 -b 1 -b 1 -colorinterp red,green,blue '/src/east" in script   # grey made RGB
    assert script.count("-b 1 -b 2 -b 3 -colorinterp red,green,blue") == 2
    assert script.count("gdalwarp ") == 2                                     # one per coordinate system
    assert script.count("-te -97 37 -96 38 -te_srs EPSG:4326") == 2
    assert "gdalbuildvrt -q -strict -input_file_list /work/inputs.txt /work/warp.vrt" in script
    assert "-co ZOOM_LEVEL=17" in script and "TILE_FORMAT=WEBP" in script and "gdaladdo" in script
    assert all("--network" in c and c[c.index("--network") + 1] == "none" for c in docker.calls)
    assert any("imagery-import" in line for line in layout.history.read_text().splitlines())
    assert said[-1].startswith("imagery layer img-20261223T142300Z")


def test_import_refuses_what_it_cannot_build_and_publishes_nothing_on_failure(layout, naip, tmp_path):
    def attempt(docker, **kw):
        kw = {"attribution": "NAIP", "now": NOW, "say": lambda *_: None, **kw}
        return imagery.import_dir(layout, docker, naip, **kw)

    with pytest.raises(OpError, match="attribution"):
        attempt(FakeDocker(infos_for(naip)), attribution=" ")
    with pytest.raises(OpError, match="max-zoom"):
        attempt(FakeDocker(infos_for(naip)), max_zoom=23)
    with pytest.raises(OpError, match="no coordinate system"):
        attempt(FakeDocker(infos_for(naip, **{"m_3909602_ne_14_060_20220707.tif": gdalinfo(None)})))
    with pytest.raises(OpError, match="only 8-bit"):
        attempt(FakeDocker(infos_for(naip, **{"m_3909602_ne_14_060_20220707.tif": gdalinfo(kind="UInt16")})))
    with pytest.raises(OpError, match="GDAL cannot read"):
        attempt(FakeDocker(infos_for(naip, **{"m_3909602_ne_14_060_20220707.tif": {"unreadable": True}})))
    with pytest.raises(OpError, match="out of memory"):
        attempt(FakeDocker(infos_for(naip), build_code=137))
    with pytest.raises(OpError, match="no tiles"):
        attempt(FakeDocker(infos_for(naip), convert_tiles=0))
    root = layout.srv / "imagery"
    assert not list(root.iterdir())                                   # no layer, no build directory left

    tif(naip / "flight-3.tif")
    with pytest.raises(OpError, match="--date"):
        attempt(FakeDocker({**infos_for(naip), "flight-3.tif": gdalinfo()}))
    meta = attempt(FakeDocker({**infos_for(naip), "flight-3.tif": gdalinfo()}), captured=date(2026, 12, 20))
    assert (meta["captured"], meta["captured_from"]) == ("2026-12-20", "2026-12-20")


# ---- fetch ----

class FakeTiles:
    """The USGS tile cache: JPEG bytes per tile, 404 where `holes`, and `flaky` failures before answering."""

    def __init__(self, holes=frozenset(), flaky=0):
        self.holes, self.flaky, self.urls, self.agents = set(holes), flaky, [], set()

    def __call__(self, req, timeout=30):
        url = req.full_url
        self.urls.append(url)
        self.agents.add(req.get_header("User-agent"))
        if self.flaky:
            self.flaky -= 1
            raise urllib.error.HTTPError(url, 503, "busy", {}, io.BytesIO())
        z, y, x = (int(v) for v in url.rsplit("/", 3)[1:])
        if (z, x, y) in self.holes:
            raise urllib.error.HTTPError(url, 404, "no tile", {}, io.BytesIO())
        return io.BytesIO(b"\xff\xd8\xff\xe0" + f"{z}/{x}/{y}".encode())


BOX = (-96.81, 32.77, -96.79, 32.79)


def test_fetch_writes_mbtiles_and_publishes(layout, monkeypatch):
    monkeypatch.setattr(imagery.time, "sleep", lambda s: None)
    total = imagery.tiles_in(BOX, 12, 14)
    x0, y0, _, _ = imagery.tile_range(BOX, 14)
    tiles = FakeTiles(holes={(14, x0, y0)}, flaky=1)
    docker = FakeDocker({})
    root = layout.srv / "imagery"

    meta = imagery.fetch(layout, docker, BOX, min_zoom=12, max_zoom=14, captured=date(2024, 6, 1), now=NOW,
                         say=lambda *_: None, opener=tiles, workers=2)
    assert tiles.agents == {"rscribe"}
    assert all(u.startswith("https://basemap.nationalmap.gov/arcgis/rest/services/USGSImageryOnly/MapServer/tile/")
               for u in tiles.urls)
    assert len(tiles.urls) == total + 1                               # one retry after the 503
    assert (meta["method"], meta["attribution"], meta["captured"]) == ("fetch", imagery.USGS_ATTRIBUTION, "2024-06-01")
    assert sorted(p.name for p in (root / meta["id"]).iterdir()) == ["imagery.pmtiles", "meta.json"]
    assert not list(root.glob(".fetch-*"))


def test_fetch_resumes_a_box_it_started(layout, monkeypatch):
    monkeypatch.setattr(imagery.time, "sleep", lambda s: None)
    monkeypatch.setattr(imagery, "BATCH", 1)
    first = FakeTiles()
    # A first run that fails on z14 leaves z12–13 behind.
    failing = FakeTiles()

    def opener(req, timeout=30):
        if "/tile/14/" in req.full_url:
            raise urllib.error.HTTPError(req.full_url, 403, "no", {}, io.BytesIO())
        return failing(req, timeout)

    with pytest.raises(OpError, match="answered 403"):
        imagery.fetch(layout, FakeDocker({}), BOX, min_zoom=12, max_zoom=14, now=NOW, say=lambda *_: None,
                      opener=opener, workers=1)
    (build,) = (layout.srv / "imagery").glob(".fetch-*")
    db = sqlite3.connect(build / "out.mbtiles")
    assert {z for (z,) in db.execute("SELECT DISTINCT zoom_level FROM tiles")} == {12, 13}
    meta_rows = dict(db.execute("SELECT name, value FROM metadata"))
    assert meta_rows == {}
    db.close()
    imagery.fetch(layout, FakeDocker({}), BOX, min_zoom=12, max_zoom=14, now=NOW, say=lambda *_: None,
                  opener=first, workers=1)
    assert first.urls and all("/tile/14/" in u for u in first.urls)   # only what was missing


def test_fetch_limits(layout):
    def attempt(bbox, **kw):
        return imagery.fetch(layout, FakeDocker({}), bbox, now=NOW, say=lambda *_: None, opener=FakeTiles(), **kw)

    with pytest.raises(OpError, match="Alaska"):
        attempt((-150.0, 61.0, -149.0, 62.0))
    with pytest.raises(OpError, match="16"):
        attempt(BOX, max_zoom=17)
    with pytest.raises(OpError, match="at most 100000"):
        attempt((-100.0, 30.0, -95.0, 35.0))
    with pytest.raises(OpError, match="no imagery"):
        imagery.fetch(layout, FakeDocker({}), BOX, min_zoom=10, max_zoom=10, now=NOW, say=lambda *_: None,
                      opener=FakeTiles(holes={(10, *imagery.tile_range(BOX, 10)[:2])}))


# ---- catalogue, remove, preflight, CLI ----

def publish(root: Path, layer: str, captured: str | None, title: str = "T") -> None:
    d = root / layer
    d.mkdir(parents=True)
    (d / "imagery.pmtiles").write_bytes(pmtiles_bytes())
    (d / "meta.json").write_text(json.dumps({"id": layer, "title": title, "captured": captured, "attribution": "A",
                                             "minzoom": 12, "maxzoom": 18, "bytes": 2**20}))


def test_layers_list_newest_capture_first_and_remove(layout, capsys):
    root = layout.srv / "imagery"
    publish(root, "img-20261201T000000Z", "2024-06-01", "Before")
    publish(root, "img-20261222T000000Z", "2026-12-21", "After the storm")
    publish(root, "img-20261223T000000Z", None, "USGS")
    (root / "img-20261224T000000Z").mkdir()                      # half-written: skipped
    publish(root, "notalayer", "2026-12-23")
    assert [m["title"] for m in imagery.layers(root)] == ["After the storm", "Before", "USGS"]
    assert imagery.checks(layout)[0][2].startswith("3 layer(s), newest captured 2026-12-21 (After the storm)")

    assert cli.run(["imagery", "list"], layout, FakeDocker({})) == 0
    out = capsys.readouterr().out.splitlines()
    assert out[0].startswith("img-20261222T000000Z  captured 2026-12-21") and len(out) == 3
    cli.run(["imagery", "remove", "img-20261201T000000Z"], layout, FakeDocker({}))
    assert [m["title"] for m in imagery.layers(root)] == ["After the storm", "USGS"]
    for bad in ("img-20261201T000000Z", "../../etc"):
        with pytest.raises(OpError):
            cli.run(["imagery", "remove", bad], layout, FakeDocker({}))
    with pytest.raises(OpError, match="attribution"):
        cli.run(["imagery", "import", str(layout.root)], layout, FakeDocker({}))
    with pytest.raises(OpError, match="--bbox"):
        cli.run(["imagery", "fetch"], layout, FakeDocker({}))


def test_preflight_says_imagery_is_optional(layout):
    assert imagery.checks(layout) == [("imagery", "ok", "no aerial imagery (optional): birdseye imagery import DIR, "
                                                        "or fetch --bbox")]


def test_the_release_bundle_carries_the_build_images():
    from birdseye import build
    assert {imagery.GDAL_IMAGE, imagery.PMTILES_IMAGE} <= set(build.TOOL_IMAGES)
