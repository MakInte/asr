"""Aerial imagery layers (Rscribe T7.31): the dated raster PMTiles that `birdseye imagery import|fetch` builds.

    GET /imagery                  the layers, newest capture first, each with its attribution and bounds
    GET /imagery.pmtiles          the newest capture's archive
    GET /imagery/{id}.pmtiles     one layer's archive (a before/after swipe reads two)

The layers live under `FV_IMAGERY_DIR` (`/srv/birdseye/imagery` on the appliance, mounted read-only), one
directory each: `img-20261223T142300Z/imagery.pmtiles` and its `meta.json`. A directory whose archive has
no PMTiles v3 header, or whose meta.json doesn't read, is left out, so a half-copied layer never shows.
MapLibre's PMTiles protocol reads an archive in byte ranges (206). Nothing here reaches outside.
"""

from __future__ import annotations

import json
import os
import re
import struct
from pathlib import Path

from fastapi import APIRouter, Depends, Request
from fastapi.responses import FileResponse

from .access import permit
from .db import Principal
from .problems import ApiError

router = APIRouter(tags=["layers"])

ID_RE = re.compile(r"^img-\d{8}T\d{6}Z$")
TILE_TYPES = {1: "mvt", 2: "png", 3: "jpg", 4: "webp", 5: "avif"}
PMTILES = "application/vnd.pmtiles"
#: What a layer shows of its meta.json; the rest (sources' hashes, build time) stays on the appliance.
FIELDS = ("id", "title", "method", "captured", "captured_from", "attribution")


def header(path: Path) -> dict | None:
    """Tile type, zooms and bounds from a PMTiles v3 header; None if it isn't one."""
    try:
        with path.open("rb") as f:
            b = f.read(127)
    except OSError:
        return None
    if len(b) < 127 or b[:7] != b"PMTiles" or b[7] != 3:
        return None
    w, s, e, n = (round(v / 1e7, 7) for v in struct.unpack_from("<iiii", b, 102))
    return {"tile_type": TILE_TYPES.get(b[99], "unknown"), "minzoom": b[100], "maxzoom": b[101],
            "bounds": [w, s, e, n]}


def catalogue(imagery_dir: str | None) -> list[dict]:
    """The readable layers, newest capture first (undated ones last). The header, not meta.json, gives the
    zooms, bounds and tile type: it is what the map will actually read."""
    root = Path(imagery_dir) if imagery_dir else None
    if root is None or not root.is_dir():
        return []
    out = []
    for d in root.iterdir():
        if not ID_RE.match(d.name):
            continue
        archive = d / "imagery.pmtiles"
        h = header(archive)
        try:
            meta = json.loads((d / "meta.json").read_text())
        except (OSError, ValueError):
            continue
        if h is None or not isinstance(meta, dict) or meta.get("id") != d.name:
            continue
        layer = {k: meta.get(k) for k in FIELDS}
        layer["title"] = layer["title"] or d.name
        layer["attribution"] = layer["attribution"] or ""
        layer["tiles"] = meta["tiles"] if isinstance(meta.get("tiles"), int) and meta["tiles"] >= 0 else 0
        layer |= h | {"bytes": archive.stat().st_size, "href": f"/api/v1/imagery/{d.name}.pmtiles"}
        out.append(layer)
    return sorted(out, key=lambda m: (m["captured"] or "", m["id"]), reverse=True)


def _serve(path: Path) -> FileResponse:
    # A layer never changes once published (a new import is a new id), so it may be cached a day.
    return FileResponse(path, media_type=PMTILES, headers={"Cache-Control": "private, max-age=86400"})


def _none() -> ApiError:
    return ApiError(404, "no_imagery", "no aerial imagery is installed (birdseye imagery import or fetch)")


@router.get("/imagery", operation_id="listImagery")
async def list_imagery(request: Request, p: Principal = Depends(permit("layer.read"))):
    return {"layers": catalogue(request.app.state.settings.imagery_dir)}


@router.get("/imagery.pmtiles", operation_id="getNewestImagery")
async def get_newest_imagery(request: Request, p: Principal = Depends(permit("layer.read"))):
    found = catalogue(request.app.state.settings.imagery_dir)
    if not found:
        raise _none()
    return _serve(Path(request.app.state.settings.imagery_dir) / found[0]["id"] / "imagery.pmtiles")


@router.get("/imagery/{layer_id}.pmtiles", operation_id="getImagery")
async def get_imagery(request: Request, layer_id: str, p: Principal = Depends(permit("layer.read"))):
    root = request.app.state.settings.imagery_dir
    if not ID_RE.match(layer_id) or not root:
        raise _none() if not root else ApiError(404, "not_found", "no such imagery layer")
    path = Path(root) / layer_id / "imagery.pmtiles"
    if header(path) is None or not os.path.isfile(Path(root) / layer_id / "meta.json"):
        raise ApiError(404, "not_found", "no such imagery layer")
    return _serve(path)
