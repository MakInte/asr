"""`birdseye imagery import DIR`, `fetch --bbox`, `list` and `remove` (Rscribe T7.31): aerial imagery layers.

Each import is its own dated layer, so the map can offer a swipe between dates (X15, before/after a storm):

    /srv/birdseye/imagery/
        img-20261223T142300Z/imagery.pmtiles   raster PMTiles (Web Mercator, 256 px WebP or JPEG tiles)
        img-20261223T142300Z/meta.json         title, capture date, attribution, bounds, zooms, sources, build
        .build-… / .fetch-…                    work in progress; never served

The api serves them read-only (`GET /imagery`, `/imagery.pmtiles` for the newest capture,
`/imagery/{id}.pmtiles`) and lists each with its attribution in `GET /layers`.

`import`: GeoTIFFs or COGs the admin brings (NAIP from the USDA or the USGS download client, a utility's own
flight, a state orthophoto programme). Built in the bundle's GDAL image with `--network none`:
each file becomes a VRT of its first three bands (one band is repeated as grey); the files of each
coordinate system are mosaicked and warped to Web Mercator with an alpha band (a state's NAIP spans several
UTM zones), and the warped mosaics are joined in one VRT that composites by that alpha; then
`gdal_translate` to MBTiles with WebP tiles (the alpha keeps the edges clear), `gdaladdo` overviews, and
go-pmtiles `convert` to PMTiles. Only 8-bit imagery; the zoom follows the imagery's resolution unless
`--max-zoom` caps it. `--bbox W,S,E,N` (degrees) crops to the territory.

`fetch`: the only command here that reaches out, run by hand. It reads the USGS National Map's cached
`USGSImageryOnly` tiles (mostly NAIP) for a box, anonymously, with a generic User-Agent; the request names
the box and nothing else. Checked 2026-12-23: USGS says National Map services and data are public domain
with "no restrictions" (usgs.gov FAQ, "What are the terms of use/licensing for map services and data from
The National Map?"), the service sets `exportTilesAllowed` (at most 100 000 tiles an export), and asks for
credit. The cache stops at zoom 16 (about 2 m a pixel in the US; z17 and up answer 404), so `import` from
the source files is sharper. Not for Alaska (its 10 m imagery has licence restrictions). No USGS page on
rate limits was found: four requests at a time, retried with backoff, and an interrupted fetch resumes.

Measured on an M5 Pro Mac, Docker VM 4 GB (2026-12-23), synthetic imagery only (flat colours, so the tiles
are tiny and the times are GDAL's, not WebP's):
    four 10 000 × 10 000 px 4-band UTM tiles at 0.6 m (a 12 km square) → z11–18, 13 553 tiles, 593 s:
        about 0.7 Mpx a second, almost all in `gdal_translate` to MBTiles and `gdaladdo`;
    two zones apart with a gap between them (65 698 × 6 463 px of mostly empty Web Mercator): 507 s, as
        the empty part costs nearly as much as imagery.
At that rate a county (2 000 km² at 0.6 m, 5.6 Gpx) takes about two and a half hours and a state's NAIP
days: crop with --bbox, cap with --max-zoom 17 (a quarter of the pixels), or import a county at a time.
Real NAIP (photographic content, larger WebP tiles) is untested.
"""

from __future__ import annotations

import hashlib
import json
import math
import re
import shutil
import sqlite3
import struct
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, date, datetime
from pathlib import Path

from .host import Docker, Layout, OpError

GDAL_IMAGE = "ghcr.io/osgeo/gdal:alpine-small-3.10.3"
PMTILES_IMAGE = "protomaps/go-pmtiles:v1.28.0"
ID_RE = re.compile(r"^img-\d{8}T\d{6}Z$")
#: NAIP names end in the capture date, sometimes followed by the processing date: …_20220707.tif
DATE_IN_NAME = re.compile(r"_(\d{8})(?:_\d{8})?\.tiff?$", re.IGNORECASE)
TIFF_MAGIC = (b"II*\0", b"MM\0*", b"II+\0", b"MM\0+")   # TIFF and BigTIFF, both byte orders
MAX_ZOOM = 22
#: Overviews down to 2^12 below the full zoom; GDAL stops by itself once a level fits in one tile.
OVERVIEWS = " ".join(str(2 ** k) for k in range(1, 13))
#: Free space wanted next to the build, per byte of source (MBTiles, then PMTiles, before the MBTiles goes).
SPACE_PER_SOURCE_BYTE = 2

USGS_TILES = "https://basemap.nationalmap.gov/arcgis/rest/services/USGSImageryOnly/MapServer/tile/{z}/{y}/{x}"
USGS_MAX_ZOOM = 16
USGS_MAX_TILES = 100_000           # the service's maxExportTilesCount
USGS_ATTRIBUTION = "USGS The National Map: Orthoimagery (USDA NAIP)"
USER_AGENT = "rscribe"
#: Alaska's box, roughly: its imagery there is licensed, not public domain.
ALASKA = (-180.0, 51.0, -129.0, 72.0)
#: Tiles fetched between commits: what an interrupted fetch can lose.
BATCH = 200

TILE_TYPES = {0: "unknown", 1: "mvt", 2: "png", 3: "jpg", 4: "webp", 5: "avif"}


def imagery_dir(layout: Layout) -> Path:
    return layout.srv / "imagery"


# ---- PMTiles v3 header (127 bytes) ----

def pmtiles_header(path: Path) -> dict:
    """The fields the catalogue shows. Raises ValueError for a file that isn't PMTiles v3."""
    with path.open("rb") as f:
        b = f.read(127)
    if len(b) < 127 or b[:7] != b"PMTiles" or b[7] != 3:
        raise ValueError("not a PMTiles v3 file")
    addressed = struct.unpack_from("<Q", b, 72)[0]
    w, s, e, n = (v / 1e7 for v in struct.unpack_from("<iiii", b, 102))
    return {"tile_type": TILE_TYPES.get(b[99], "unknown"), "minzoom": b[100], "maxzoom": b[101],
            "bounds": [w, s, e, n], "tiles": addressed}


# ---- arguments ----

def parse_bbox(text: str) -> tuple[float, float, float, float]:
    try:
        w, s, e, n = (float(v) for v in text.split(","))
    except ValueError:
        raise OpError("--bbox is W,S,E,N in degrees, e.g. -97.2,32.6,-96.5,33.1") from None
    if not (-180 <= w < e <= 180 and -85.05 <= s < n <= 85.05):
        raise OpError("--bbox: west < east within ±180 and south < north within ±85.05 degrees")
    return w, s, e, n


def parse_date(text: str) -> date:
    try:
        return date.fromisoformat(text)
    except ValueError:
        raise OpError(f"--date {text}: give the capture date as YYYY-MM-DD") from None


def capture_dates(names: list[str]) -> tuple[date, date] | None:
    """The first and last capture date in NAIP-style names, or None if any name has none."""
    found = []
    for name in names:
        m = DATE_IN_NAME.search(name)
        if not m:
            return None
        try:
            found.append(datetime.strptime(m.group(1), "%Y%m%d").date())
        except ValueError:
            return None
    return (min(found), max(found)) if found else None


def sources(src: Path) -> list[Path]:
    """The GeoTIFFs under `src` (a file or a directory, searched recursively), checked by their first bytes."""
    if src.is_file():
        files = [src]
    elif src.is_dir():
        files = sorted(p for p in src.rglob("*") if p.is_file() and p.suffix.lower() in (".tif", ".tiff"))
    else:
        raise OpError(f"no file or directory {src}")
    if not files:
        raise OpError(f"no .tif or .tiff files under {src}")
    for p in files:
        with p.open("rb") as f:
            if f.read(4) not in TIFF_MAGIC:
                raise OpError(f"{p.name} is not a TIFF")
    return files


def _sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def _stamp(now: datetime) -> str:
    return now.strftime("%Y%m%dT%H%M%SZ")


# ---- the build, shared by import and fetch ----

def _convert(docker: Docker, build: Path, image: str) -> dict:
    """MBTiles → PMTiles with go-pmtiles, offline. Returns the new file's header."""
    code, out = docker.run(["run", "--rm", "--network", "none", "-v", f"{build}:/work", image,
                            "convert", "/work/out.mbtiles", "/work/imagery.pmtiles"], check=False, timeout=6 * 3600)
    target = build / "imagery.pmtiles"
    if code or not target.is_file():
        raise OpError(f"pmtiles convert failed ({code}); nothing was published\n{out[-500:]}")
    try:
        header = pmtiles_header(target)
    except ValueError as e:
        raise OpError(f"pmtiles convert wrote no readable file ({e}); nothing was published") from e
    if header["tiles"] == 0:
        raise OpError("the imagery made no tiles (outside --bbox?); nothing was published")
    return header


def _publish(layout: Layout, root: Path, build: Path, final: Path, meta: dict, *, history: bool, say) -> dict:
    for leftover in ("out.mbtiles", "build.sh", "files.txt", "inputs.txt", "warp.vrt"):
        (build / leftover).unlink(missing_ok=True)
    shutil.rmtree(build / "vrt", ignore_errors=True)
    meta["bytes"] = (build / "imagery.pmtiles").stat().st_size
    (build / "meta.json").write_text(json.dumps(meta, indent=1) + "\n")
    build.rename(final)
    if history:
        layout.log("imagery-" + meta["method"], layer=meta["id"], captured=meta.get("captured"),
                   sources=len(meta.get("sources", [])))
    when = meta.get("captured") or "an unknown date"
    say(f"imagery layer {meta['id']} ({meta['title']}, captured {when}) is served; "
        f"z{meta['minzoom']}–{meta['maxzoom']}, {meta['bytes'] / 2**20:.1f} MB")
    return meta


def _inspect(docker: Docker, src_root: Path, rels: list[str], build: Path, image: str) -> list[dict]:
    (build / "files.txt").write_text("".join(r + "\n" for r in rels))
    script = ('while IFS= read -r f; do gdalinfo -json "/src/$f" 2>/dev/null || echo \'{"unreadable": true}\'; '
              'echo "@@END@@"; done < /work/files.txt')
    code, out = docker.run(["run", "--rm", "--network", "none", "-v", f"{src_root}:/src:ro", "-v", f"{build}:/work",
                            "--entrypoint", "sh", image, "-c", script], check=False, timeout=3600)
    if code:
        raise OpError(f"reading the imagery's headers failed ({code}); is Docker running?")
    parts = [p.strip() for p in out.split("@@END@@")][:len(rels)]
    if len(parts) != len(rels):
        raise OpError("reading the imagery's headers gave fewer answers than files")
    infos = []
    for rel, part in zip(rels, parts):
        try:
            info = json.loads(part)
        except json.JSONDecodeError:
            info = {"unreadable": True}
        if info.get("unreadable"):
            raise OpError(f"{rel}: GDAL cannot read it")
        bands = info.get("bands") or []
        if not (info.get("coordinateSystem") or {}).get("wkt"):
            raise OpError(f"{rel} has no coordinate system: give georeferenced GeoTIFFs")
        if not bands or any(b.get("type") != "Byte" for b in bands):
            raise OpError(f"{rel}: only 8-bit imagery (it has {', '.join(b.get('type', '?') for b in bands)})")
        infos.append({"bands": len(bands), "size": info.get("size"), "crs": info["coordinateSystem"]["wkt"]})
    return infos


def import_dir(layout: Layout, docker: Docker, src: Path, *, attribution: str, title: str | None = None,
               captured: date | None = None, bbox: tuple[float, float, float, float] | None = None,
               max_zoom: int | None = None, data_dir: Path | None = None, gdal_image: str = GDAL_IMAGE,
               pmtiles_image: str = PMTILES_IMAGE, now: datetime | None = None, say=print) -> dict:
    """Builds one dated imagery layer from GeoTIFFs. A failed build publishes nothing."""
    if not attribution.strip():
        raise OpError("--attribution is required: who made the imagery, as the map must credit it")
    if max_zoom is not None and not 0 <= max_zoom <= MAX_ZOOM:
        raise OpError(f"--max-zoom is 0..{MAX_ZOOM}")
    files = sources(src)
    src_root = src if src.is_dir() else src.parent
    rels = [str(p.relative_to(src_root)) for p in files]
    if any("\n" in r for r in rels):
        raise OpError("a file name has a line break in it; rename it")
    dates = (captured, captured) if captured else capture_dates([p.name for p in files])
    if dates is None:
        raise OpError("the file names carry no capture date (NAIP-style …_YYYYMMDD.tif): give --date YYYY-MM-DD")
    root = data_dir or imagery_dir(layout)
    root.mkdir(parents=True, exist_ok=True)
    size = sum(p.stat().st_size for p in files)
    free = shutil.disk_usage(root).free
    if free < size * SPACE_PER_SOURCE_BYTE:
        raise OpError(f"{free / 2**30:.1f} GiB free under {root}; {len(files)} files of {size / 2**30:.2f} GiB "
                      f"need about {size * SPACE_PER_SOURCE_BYTE / 2**30:.1f} GiB")
    now = now or datetime.now(UTC)
    layer = f"img-{_stamp(now)}"
    build, final = root / f".build-{_stamp(now)}", root / layer
    if build.exists() or final.exists():
        raise OpError(f"{final} exists already; wait a second and run it again")
    build.mkdir()
    try:
        say(f"reading {len(files)} files ({size / 2**20:.0f} MB)")
        infos = _inspect(docker, src_root, rels, build, gdal_image)
        digests = [_sha256(p) for p in files]
        (build / "vrt").mkdir()
        lines = ["set -e"]
        for i, (rel, info) in enumerate(zip(rels, infos)):
            bands = "-b 1 -b 2 -b 3" if info["bands"] >= 3 else "-b 1 -b 1 -b 1"
            lines.append(f"gdal_translate -q -of VRT {bands} -colorinterp red,green,blue '/src/{_sh(rel)}' "
                         f"/work/vrt/{i}.vrt")
        # `gdalwarp -of VRT` reads only its first source, so each coordinate system is mosaicked first and
        # warped on its own; the warped mosaics (with alpha) then make one VRT, which composites by the alpha.
        groups: dict[str, list[int]] = {}
        for i, info in enumerate(infos):
            groups.setdefault(info["crs"], []).append(i)
        crop = f"-te {bbox[0]} {bbox[1]} {bbox[2]} {bbox[3]} -te_srs EPSG:4326 " if bbox else ""
        for g, members in enumerate(groups.values()):
            (build / "vrt" / f"g{g}.txt").write_text("".join(f"/work/vrt/{i}.vrt\n" for i in members))
            lines += [f"gdalbuildvrt -q -strict -input_file_list /work/vrt/g{g}.txt /work/vrt/c{g}.vrt",
                      f"gdalwarp -q -t_srs EPSG:3857 -r bilinear -dstalpha -of VRT {crop}/work/vrt/c{g}.vrt "
                      f"/work/vrt/p{g}.vrt"]
        (build / "inputs.txt").write_text("".join(f"/work/vrt/p{g}.vrt\n" for g in range(len(groups))))
        zoom = f"-co ZOOM_LEVEL={max_zoom} " if max_zoom is not None else ""
        lines += [
            "gdalbuildvrt -q -strict -input_file_list /work/inputs.txt /work/warp.vrt",
            f"gdal_translate -q -of MBTILES -co TILE_FORMAT=WEBP -co QUALITY=80 -co RESAMPLING=BILINEAR {zoom}"
            "-co NAME=imagery --config GDAL_CACHEMAX 512 --config GDAL_NUM_THREADS ALL_CPUS /work/warp.vrt /work/out.mbtiles",
            f"gdaladdo -q -r average /work/out.mbtiles {OVERVIEWS}",
        ]
        (build / "build.sh").write_text("\n".join(lines) + "\n")
        say("building the tiles")
        started = time.monotonic()
        code, _ = docker.run(["run", "--rm", "--network", "none", "-v", f"{src_root}:/src:ro", "-v", f"{build}:/work",
                              "--entrypoint", "sh", gdal_image, "-c", "sh /work/build.sh > /work/build.log 2>&1"],
                             check=False, timeout=12 * 3600)
        if code or not (build / "out.mbtiles").is_file():
            log = build / "build.log"
            tail = "\n".join(log.read_text(errors="replace").splitlines()[-5:]) if log.is_file() else ""
            hint = " (killed: probably out of memory)" if code == 137 else ""
            raise OpError(f"the imagery build failed ({code}){hint}; nothing was published\n{tail}")
        say("packing PMTiles")
        header = _convert(docker, build, pmtiles_image)
        meta = {
            "id": layer, "method": "import", "title": title or f"Aerial imagery {dates[1].isoformat()}",
            "captured": dates[1].isoformat(), "captured_from": dates[0].isoformat(), "attribution": attribution.strip(),
            "bounds": header["bounds"], "minzoom": header["minzoom"], "maxzoom": header["maxzoom"],
            "tile_type": header["tile_type"], "tiles": header["tiles"],
            "sources": [{"name": r, "sha256": d, "bytes": p.stat().st_size} for r, d, p in zip(rels, digests, files)],
            "bbox": list(bbox) if bbox else None,
            "built_at": now.replace(microsecond=0).isoformat(), "build_seconds": round(time.monotonic() - started),
            "images": [gdal_image, pmtiles_image],
        }
        return _publish(layout, root, build, final, meta, history=data_dir is None, say=say)
    except BaseException:
        shutil.rmtree(build, ignore_errors=True)
        raise


def _sh(text: str) -> str:
    """For inside single quotes in sh."""
    return text.replace("'", "'\\''")


# ---- fetch: USGS National Map tiles ----

def tile_range(bbox: tuple[float, float, float, float], z: int) -> tuple[int, int, int, int]:
    """(x0, y0, x1, y1), inclusive, of the Web Mercator tiles covering the box at zoom z."""
    w, s, e, n = bbox
    count = 2 ** z

    def x(lon):
        return min(count - 1, max(0, int((lon + 180) / 360 * count)))

    def y(lat):
        r = math.radians(lat)
        return min(count - 1, max(0, int((1 - math.asinh(math.tan(r)) / math.pi) / 2 * count)))

    return x(w), y(n), x(e - 1e-12), y(s + 1e-12)


def tiles_in(bbox, min_zoom: int, max_zoom: int) -> int:
    total = 0
    for z in range(min_zoom, max_zoom + 1):
        x0, y0, x1, y1 = tile_range(bbox, z)
        total += (x1 - x0 + 1) * (y1 - y0 + 1)
    return total


def _overlaps(a, b) -> bool:
    return a[0] < b[2] and b[0] < a[2] and a[1] < b[3] and b[1] < a[3]


def _get(url: str, opener, tries: int = 4) -> bytes | None:
    """The tile's bytes, None where the service has no tile (404). Retries other failures with backoff."""
    for attempt in range(tries):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
            with opener(req, timeout=30) as r:
                return r.read()
        except urllib.error.HTTPError as e:
            if e.code == 404:
                return None
            if e.code not in (429, 500, 502, 503, 504) or attempt == tries - 1:
                raise OpError(f"the USGS service answered {e.code} for {url}; run fetch again to resume") from e
        except (urllib.error.URLError, TimeoutError, OSError) as e:
            if attempt == tries - 1:
                raise OpError(f"cannot reach the USGS service ({e}); run fetch again to resume") from e
        time.sleep(2 ** attempt)
    return None


def fetch(layout: Layout, docker: Docker, bbox: tuple[float, float, float, float], *, min_zoom: int = 8,
          max_zoom: int = USGS_MAX_ZOOM, title: str | None = None, captured: date | None = None,
          max_tiles: int = USGS_MAX_TILES, data_dir: Path | None = None, pmtiles_image: str = PMTILES_IMAGE,
          opener=urllib.request.urlopen, workers: int = 4, now: datetime | None = None, say=print) -> dict:
    """Builds one imagery layer from the USGS National Map's cached imagery tiles for `bbox`."""
    if _overlaps(bbox, ALASKA):
        raise OpError("the USGS imagery over Alaska is licensed, not public domain: import your own files instead")
    if not 0 <= min_zoom <= max_zoom <= USGS_MAX_ZOOM:
        raise OpError(f"zooms must be 0 <= --min-zoom <= --max-zoom <= {USGS_MAX_ZOOM} (the service's deepest)")
    total = tiles_in(bbox, min_zoom, max_zoom)
    if total > max_tiles:
        raise OpError(f"{total} tiles at z{min_zoom}–{max_zoom}; at most {max_tiles} an export: "
                      "use a smaller --bbox or a lower --max-zoom")
    root = data_dir or imagery_dir(layout)
    root.mkdir(parents=True, exist_ok=True)
    key = hashlib.sha256(json.dumps([bbox, min_zoom, max_zoom]).encode()).hexdigest()[:12]
    build = root / f".fetch-{key}"     # the same box and zooms resume into the same place
    build.mkdir(exist_ok=True)
    db = sqlite3.connect(build / "out.mbtiles")
    try:
        db.executescript("""
            CREATE TABLE IF NOT EXISTS metadata (name text PRIMARY KEY, value text);
            CREATE TABLE IF NOT EXISTS tiles (zoom_level integer, tile_column integer, tile_row integer,
                                              tile_data blob, PRIMARY KEY (zoom_level, tile_column, tile_row));
            CREATE TABLE IF NOT EXISTS missing (z integer, x integer, y integer, PRIMARY KEY (z, x, y));""")
        have = {(z, x, (2 ** z - 1) - row) for z, x, row in db.execute(
            "SELECT zoom_level, tile_column, tile_row FROM tiles")} | set(db.execute("SELECT z, x, y FROM missing"))
        todo = []
        for z in range(min_zoom, max_zoom + 1):
            x0, y0, x1, y1 = tile_range(bbox, z)
            todo += [(z, x, y) for x in range(x0, x1 + 1) for y in range(y0, y1 + 1) if (z, x, y) not in have]
        say(f"{total} tiles at z{min_zoom}–{max_zoom}; {total - len(todo)} already here, fetching {len(todo)}")
        done = 0
        with ThreadPoolExecutor(max_workers=workers) as pool:
            for start in range(0, len(todo), BATCH):
                batch = todo[start:start + BATCH]
                got = list(pool.map(lambda t: _get(USGS_TILES.format(z=t[0], y=t[2], x=t[1]), opener), batch))
                for (z, x, y), data in zip(batch, got):
                    if data is None:
                        db.execute("INSERT OR IGNORE INTO missing VALUES (?, ?, ?)", (z, x, y))
                    else:
                        db.execute("INSERT OR REPLACE INTO tiles VALUES (?, ?, ?, ?)", (z, x, 2 ** z - 1 - y, data))
                db.commit()
                done += len(batch)
                if done % 2000 < BATCH or done == len(todo):
                    say(f"  {done}/{len(todo)}")
        n = db.execute("SELECT count(*) FROM tiles").fetchone()[0]
        if n == 0:
            raise OpError("the USGS service has no imagery in that box")
        fmt = "png" if db.execute("SELECT substr(tile_data, 1, 4) FROM tiles LIMIT 1").fetchone()[0] == \
            b"\x89PNG" else "jpg"
        for k, v in {"name": "imagery", "format": fmt, "type": "overlay", "minzoom": min_zoom, "maxzoom": max_zoom,
                     "bounds": ",".join(str(v) for v in bbox), "attribution": USGS_ATTRIBUTION}.items():
            db.execute("INSERT OR REPLACE INTO metadata VALUES (?, ?)", (k, str(v)))
        db.commit()
    finally:
        db.close()
    say("packing PMTiles")
    header = _convert(docker, build, pmtiles_image)
    now = now or datetime.now(UTC)
    layer = f"img-{_stamp(now)}"
    final = root / layer
    if final.exists():
        raise OpError(f"{final} exists already; wait a second and run it again")
    meta = {
        "id": layer, "method": "fetch", "title": title or "USGS imagery",
        "captured": captured.isoformat() if captured else None, "captured_from": None,
        "attribution": USGS_ATTRIBUTION, "bounds": header["bounds"], "minzoom": header["minzoom"],
        "maxzoom": header["maxzoom"], "tile_type": header["tile_type"], "tiles": header["tiles"],
        "sources": [{"name": "USGSImageryOnly", "url": USGS_TILES, "fetched_at": now.replace(microsecond=0).isoformat()}],
        "bbox": list(bbox), "built_at": now.replace(microsecond=0).isoformat(), "images": [pmtiles_image],
    }
    return _publish(layout, root, build, final, meta, history=data_dir is None, say=say)


# ---- list, remove, preflight ----

def layers(root: Path) -> list[dict]:
    """The published layers, newest capture first (undated last), skipping any that don't read."""
    out = []
    for d in sorted(root.glob("img-*")) if root.is_dir() else []:
        try:
            meta = json.loads((d / "meta.json").read_text())
            pmtiles_header(d / "imagery.pmtiles")
        except (OSError, ValueError):
            continue
        if ID_RE.match(meta.get("id", "")) and meta["id"] == d.name:
            out.append(meta)
    return sorted(out, key=lambda m: (m.get("captured") or "", m["id"]), reverse=True)


def remove(layout: Layout, layer: str, *, data_dir: Path | None = None, say=print) -> None:
    if not ID_RE.match(layer):
        raise OpError(f"{layer}: layer ids look like img-20261223T142300Z (birdseye imagery list)")
    root = data_dir or imagery_dir(layout)
    if not (root / layer).is_dir():
        raise OpError(f"no imagery layer {layer}")
    shutil.rmtree(root / layer)
    if data_dir is None:
        layout.log("imagery-remove", layer=layer)
    say(f"removed {layer}")


def checks(layout: Layout) -> list[tuple[str, str, str]]:
    """imagery: optional; how many layers and the newest capture."""
    found = layers(imagery_dir(layout))
    if not found:
        return [("imagery", "ok", "no aerial imagery (optional): birdseye imagery import DIR, or fetch --bbox")]
    newest = found[0]
    size = sum(m.get("bytes", 0) for m in found)
    return [("imagery", "ok", f"{len(found)} layer(s), newest captured {newest.get('captured') or 'unknown'} "
                              f"({newest['title']}); {size / 2**30:.1f} GiB")]
