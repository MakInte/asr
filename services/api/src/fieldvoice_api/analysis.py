"""Spatial trends for the report analysis page (Rscribe plan T7.23): where faults cluster.

    GET /analysis/hotspots  Getis-Ord Gi* per square cell: z, a permutation p-value, and hot / cold / ns
    GET /analysis/density   a kernel-density grid of the same faults
    GET /analysis/timeline  how many faults were filed per 15 minutes, hour or day, by type and severity (T7.24)

Both take the same filters: `from` / `to` (when the fault was filed; the last 30 days when neither is
given and there is no `storm`), `storm` (a storm event id), `hazard` (a hazard type) and `cell_m`. They read
the caller's faults (RLS: a restricted user's analysis covers only their territories), leaving out cancelled
faults and ones marked `duplicate`, so a group of duplicates counts once. The tile layer `fault_density`
(tiles.py) shows the density of the faults on the map, without filters.

**Cells.** Faults are counted per square cell of `cell_m` metres in the UTM zone of their centre (the org has
no projected CRS of its own; the response names the one used, e.g. EPSG:32612). The grid covers the faults'
extent plus one ring of empty cells, because empty cells are what make a cold spot. At most `MAX_CELLS`.

**Gi\\*.** Each cell's neighbourhood is itself and its 8 neighbours (queen contiguity, `star=True`), with
binary weights. z is Getis and Ord's (1995) standardised Gi\\*: the same as `esda.G_Local(y, w,
transform="B", star=1)` to rounding.
The p-value is a conditional permutation one, drawn as PySAL `esda.G_Local` draws it: each cell keeps its
own count, its neighbours' counts are drawn at random from the other cells (`PERMUTATIONS` times, a fixed seed
so the same data gives the same answer). p is (draws at least as extreme in z's direction + 1) / (perms + 1).
esda instead folds the share of draws at least as high, which makes a lone fault among empty cells (tied with
every draw) look significant; on data without such ties the two agree. A cell is `hot` (z > 0) or `cold` (z < 0) when p <= `ALPHA`, else `ns`. The plan named esda and libpysal;
this is the same statistic in numpy, checked against esda in `tests/test_analysis.py` when esda is
installed (a dev dependency only), so the server doesn't carry pandas, scipy and scikit-learn. On the Mac
20,000 cells take about 1.6 s.

**Density.** A quartic (biweight) kernel, `bandwidth_m` (default 3 cells), evaluated at each cell centre;
faults per square kilometre.

Results are cached in the process per (org, filters, data version). The data version is a digest of the
faults the caller can see (ids and last change), so any change to them, or another caller's narrower view,
misses the cache.
"""

from __future__ import annotations

import math
from collections import OrderedDict
from datetime import UTC, datetime, timedelta
from typing import Annotated, Any, Literal

import numpy as np
from fastapi import APIRouter, Depends, Query, Request

from .access import permit
from .db import Principal
from .problems import ApiError

router = APIRouter(tags=["analysis"])

STM = r"^stm_[0-9a-f]{32}$"
HAZARD = r"^[a-z][a-z0-9_]{0,47}$"
MAX_CELLS = 20_000
PERMUTATIONS = 999
ALPHA = 0.05
SEED = 12345
DEFAULT_DAYS = 30
CACHE_SIZE = 128

_cache: OrderedDict[tuple, dict] = OrderedDict()


# ---- the statistics (pure) ---------------------------------------------------------------------


def neighbours(shape: tuple[int, int]) -> list[np.ndarray]:
    """For each cell of a rows x cols grid (row-major), the indices of itself and its queen neighbours."""
    rows, cols = shape
    out = []
    for r in range(rows):
        for c in range(cols):
            out.append(np.array([rr * cols + cc for rr in range(max(0, r - 1), min(rows, r + 2))
                                 for cc in range(max(0, c - 1), min(cols, c + 2))], dtype=np.int64))
    return out


def gi_star(y: np.ndarray, hood: list[np.ndarray], permutations: int = PERMUTATIONS,
            seed: int = SEED) -> tuple[np.ndarray, np.ndarray]:
    """Gi* z-scores and folded conditional-permutation p-values for values [y] with neighbourhoods [hood]
    (each including the cell itself), binary weights."""
    y = np.asarray(y, dtype=float)
    n = y.size
    k = np.array([h.size for h in hood], dtype=float)
    local = np.array([y[h].sum() for h in hood])
    mean = y.mean()
    s = math.sqrt(max((y ** 2).mean() - mean ** 2, 0.0))
    z = np.zeros(n)
    if n < 2 or s == 0:
        return z, np.ones(n)
    denom = s * np.sqrt((n * k - k ** 2) / (n - 1))
    with np.errstate(divide="ignore", invalid="ignore"):
        z = np.where(denom > 0, (local - mean * k) / denom, 0.0)
    if permutations <= 0:
        from math import erfc

        return z, np.array([erfc(abs(v) / math.sqrt(2)) / 2 for v in z])

    # esda's scheme: one random draw of (max k - 1) distinct "other" positions per permutation, shared by
    # every cell; position j stands for cell j, or j + 1 at and after the cell itself.
    rng = np.random.default_rng(seed)
    m = int(k.max()) - 1
    draws = np.argsort(rng.random((permutations, n - 1)), axis=1)[:, :m] if m > 0 else np.zeros((permutations, 0), int)
    p = np.ones(n)
    for start in range(0, n, 256):
        cells = np.arange(start, min(n, start + 256))
        idx = draws[None, :, :] + (draws[None, :, :] >= cells[:, None, None])        # (cells, perms, m)
        vals = y[idx]
        take = (np.arange(m)[None, None, :] < (k[cells] - 1)[:, None, None])
        sums = (vals * take).sum(axis=2) + y[cells][:, None]                           # (cells, perms)
        # In z's direction: as high or higher for a positive z, as low or lower for a negative one. (esda folds
        # the upper count instead, so where most cells are empty a lone fault, tied with every draw, came
        # out p = 0.001 and hot.)
        upper = (sums >= local[cells][:, None]).sum(axis=1)
        lower = (sums <= local[cells][:, None]).sum(axis=1)
        extreme = np.where(z[cells] > 0, upper, np.where(z[cells] < 0, lower, permutations))
        p[cells] = (extreme + 1) / (permutations + 1)
    return z, p


def classify(z: np.ndarray, p: np.ndarray, alpha: float = ALPHA) -> list[str]:
    return ["hot" if pv <= alpha and zv > 0 else "cold" if pv <= alpha and zv < 0 else "ns" for zv, pv in zip(z, p)]


def quartic_density(points: np.ndarray, centres: np.ndarray, bandwidth: float) -> np.ndarray:
    """Faults per km² at each centre: Σ 3/(π h²) (1 - (d/h)²)² over points within h (metres, projected)."""
    out = np.zeros(len(centres))
    if len(points) == 0:
        return out
    for start in range(0, len(centres), 2048):
        c = centres[start:start + 2048]
        d2 = ((c[:, None, :] - points[None, :, :]) ** 2).sum(axis=2) / bandwidth ** 2
        out[start:start + 2048] = np.where(d2 < 1, (1 - d2) ** 2, 0).sum(axis=1) * 3 / (math.pi * bandwidth ** 2)
    return out * 1e6


def utm_srid(lon: float, lat: float) -> int:
    zone = min(60, max(1, int((lon + 180) // 6) + 1))
    return (32600 if lat >= 0 else 32700) + zone


# ---- reading the faults ----------------------------------------------------------------------------


def _window(from_: datetime | None, to: datetime | None, storm: str | None) -> dict[str, Any]:
    """The time filter: as given, or the last `DEFAULT_DAYS` by the database's clock when there is none."""
    fix = lambda t: t.replace(tzinfo=UTC) if t is not None and t.tzinfo is None else t  # noqa: E731
    from_, to = fix(from_), fix(to)
    if from_ is not None and to is not None and from_ >= to:
        raise ApiError(400, "invalid_window", "`from` must be before `to`")
    days = DEFAULT_DAYS if from_ is None and to is None and storm is None else None
    return {"from": from_, "to": to, "days": days}


WHERE = """f.status NOT IN ('cancelled', 'duplicate')
  AND (%(from)s::timestamptz IS NULL OR f.created_at >= %(from)s)
  AND (%(to)s::timestamptz IS NULL OR f.created_at < %(to)s)
  AND (%(days)s::int IS NULL OR f.created_at >= now() - make_interval(days => %(days)s::int))
  AND (%(storm)s::text IS NULL OR f.storm_event_id = %(storm)s)
  AND (%(hazard)s::text IS NULL OR f.hazard_type = %(hazard)s)"""


async def _faults(conn, args: dict) -> dict:
    """The data version (a digest of the faults' ids and versions), how many, and their centre, under the
    caller's RLS."""
    return await (await conn.execute(
        f"""SELECT count(*) AS n, md5(coalesce(string_agg(f.id || ':' || f.version, ',' ORDER BY f.id), '')) AS h,
                   avg(ST_X(f.geom::geometry)) AS lon, avg(ST_Y(f.geom::geometry)) AS lat
            FROM app.hazard_flag f WHERE {WHERE}""", args)).fetchone()


async def _grid(conn, args: dict, cell_m: float) -> dict[str, Any]:
    """The faults counted per cell, the grid's shape and origin, in the UTM zone of their centre."""
    v = await _faults(conn, args)
    version = f"{v['n']}:{v['h']}"
    if v["n"] == 0:
        return {"version": version, "srid": None, "counts": np.zeros(0), "shape": (0, 0), "origin": (0, 0),
                "xy": np.zeros((0, 2)), "n": 0}
    lon, lat = float(v["lon"]), float(v["lat"])
    srid = utm_srid(lon, lat)
    pts = await (await conn.execute(
        f"""SELECT ST_X(p) AS x, ST_Y(p) AS y FROM (SELECT ST_Transform(f.geom::geometry, %(srid)s) AS p
            FROM app.hazard_flag f WHERE {WHERE}) t""", {**args, "srid": srid})).fetchall()
    xy = np.array([[r["x"], r["y"]] for r in pts], dtype=float)
    i = np.floor(xy[:, 0] / cell_m).astype(np.int64)
    j = np.floor(xy[:, 1] / cell_m).astype(np.int64)
    i0, j0 = int(i.min()) - 1, int(j.min()) - 1
    cols, rows_n = int(i.max()) + 2 - i0, int(j.max()) + 2 - j0
    if cols * rows_n > MAX_CELLS:
        raise ApiError(422, "too_many_cells", f"{cols * rows_n} cells of {cell_m:g} m: use a larger cell_m "
                                              f"or a narrower filter (at most {MAX_CELLS})")
    counts = np.zeros(rows_n * cols)
    np.add.at(counts, (j - j0) * cols + (i - i0), 1)
    return {"version": version, "srid": srid, "counts": counts, "shape": (rows_n, cols), "origin": (i0, j0),
            "xy": xy, "n": len(xy)}


async def _polygons(conn, g: dict, cells: list[int], cell_m: float) -> list[dict]:
    """Each cell's square as a GeoJSON polygon in WGS 84."""
    if not cells:
        return []
    rows_n, cols = g["shape"]
    i0, j0 = g["origin"]
    xs = [float((i0 + c % cols) * cell_m) for c in cells]
    ys = [float((j0 + c // cols) * cell_m) for c in cells]
    got = await (await conn.execute(
        """SELECT ST_AsGeoJSON(ST_Transform(ST_MakeEnvelope(x, y, x + %s, y + %s, %s), 4326), 7)::jsonb AS g
           FROM unnest(%s::float8[], %s::float8[]) WITH ORDINALITY AS t(x, y, n) ORDER BY n""",
        (cell_m, cell_m, g["srid"], xs, ys))).fetchall()
    return [r["g"] for r in got]


def _key(p: Principal, kind: str, params: tuple, version: str) -> tuple:
    return (str(p.org_id), kind, params, version)


def _cached(key: tuple) -> dict | None:
    hit = _cache.get(key)
    if hit is not None:
        _cache.move_to_end(key)
    return hit


def _store(key: tuple, value: dict) -> dict:
    _cache[key] = value
    while len(_cache) > CACHE_SIZE:
        _cache.popitem(last=False)
    return value


def _meta(g: dict, cell_m: float, args: dict) -> dict:
    return {"crs": f"EPSG:{g['srid']}" if g["srid"] else None, "cell_m": cell_m, "faults": g["n"],
            "cells": int(g["counts"].size), "data_version": g["version"],
            "filters": {"from": args["from"].isoformat() if args["from"] else None,
                        "to": args["to"].isoformat() if args["to"] else None,
                        "days": args["days"], "storm": args["storm"], "hazard": args["hazard"]}}


# ---- routes ------------------------------------------------------------------------------------------


Cell = Annotated[float, Query(ge=50, le=5000)]


@router.get("/analysis/hotspots", operation_id="getHotspots")
async def hotspots(request: Request, p: Principal = Depends(permit("analysis.read")),
                   from_: Annotated[datetime | None, Query(alias="from")] = None,
                   to: Annotated[datetime | None, Query()] = None,
                   storm: Annotated[str | None, Query(pattern=STM)] = None,
                   hazard: Annotated[str | None, Query(pattern=HAZARD)] = None,
                   cell_m: Cell = 500) -> dict[str, Any]:
    """Hot and cold spots of faults (Getis-Ord Gi*), as a GeoJSON FeatureCollection of cells. Cells with no
    fault and no significant result are left out."""
    window = _window(from_, to, storm)
    args = {**window, "storm": storm, "hazard": hazard}
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        g = await _grid(conn, args, cell_m)
        key = _key(p, "hotspots", (from_, to, storm, hazard, cell_m), g["version"])
        if (hit := _cached(key)) is not None:
            return hit
        out = {"type": "FeatureCollection", **_meta(g, cell_m, args), "permutations": PERMUTATIONS,
               "alpha": ALPHA, "features": []}
        if g["n"] == 0:
            return _store(key, out)
        z, pv = gi_star(g["counts"], neighbours(g["shape"]))
        cls = classify(z, pv)
        keep = [c for c in range(g["counts"].size) if g["counts"][c] > 0 or cls[c] != "ns"]
        polys = await _polygons(conn, g, keep, cell_m)
    cols = g["shape"][1]
    out["features"] = [{"type": "Feature", "geometry": poly,
                        "properties": {"col": c % cols, "row": c // cols, "count": int(g["counts"][c]),
                                       "z": round(float(z[c]), 3), "p": round(float(pv[c]), 4), "class": cls[c]}}
                       for c, poly in zip(keep, polys)]
    out["hot"] = sum(1 for c in keep if cls[c] == "hot")
    out["cold"] = sum(1 for c in keep if cls[c] == "cold")
    return _store(key, out)


@router.get("/analysis/density", operation_id="getFaultDensity")
async def density(request: Request, p: Principal = Depends(permit("analysis.read")),
                  from_: Annotated[datetime | None, Query(alias="from")] = None,
                  to: Annotated[datetime | None, Query()] = None,
                  storm: Annotated[str | None, Query(pattern=STM)] = None,
                  hazard: Annotated[str | None, Query(pattern=HAZARD)] = None,
                  cell_m: Cell = 250,
                  bandwidth_m: Annotated[float | None, Query(ge=50, le=20000)] = None) -> dict[str, Any]:
    """Fault density (faults per km², quartic kernel) per cell, as a GeoJSON FeatureCollection; cells with no
    density are left out. The map layer of the same is the `fault_density` tile layer."""
    window = _window(from_, to, storm)
    h = bandwidth_m or 3 * cell_m
    args = {**window, "storm": storm, "hazard": hazard}
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        g = await _grid(conn, args, cell_m)
        key = _key(p, "density", (from_, to, storm, hazard, cell_m, h), g["version"])
        if (hit := _cached(key)) is not None:
            return hit
        out = {"type": "FeatureCollection", **_meta(g, cell_m, args), "bandwidth_m": h, "unit": "faults/km2",
               "features": []}
        if g["n"] == 0:
            return _store(key, out)
        rows_n, cols = g["shape"]
        i0, j0 = g["origin"]
        # The grid's one-cell ring may not reach the kernel's edge: widen it to the bandwidth.
        ring = max(0, math.ceil(h / cell_m) - 1)
        if (rows_n + 2 * ring) * (cols + 2 * ring) > MAX_CELLS:
            raise ApiError(422, "too_many_cells", "use a larger cell_m or a smaller bandwidth_m")
        g = {**g, "shape": (rows_n + 2 * ring, cols + 2 * ring), "origin": (i0 - ring, j0 - ring)}
        rows_n, cols = g["shape"]
        i0, j0 = g["origin"]
        idx = np.arange(rows_n * cols)
        centres = np.stack([(i0 + idx % cols + 0.5) * cell_m, (j0 + idx // cols + 0.5) * cell_m], axis=1)
        d = quartic_density(g["xy"], centres, h)
        keep = [int(c) for c in idx if d[c] > 0]
        polys = await _polygons(conn, g, keep, cell_m)
    out["cells"] = rows_n * cols
    out["max"] = round(float(d.max()), 3)
    out["features"] = [{"type": "Feature", "geometry": poly,
                        "properties": {"col": c % cols, "row": c // cols, "density": round(float(d[c]), 3)}}
                       for c, poly in zip(keep, polys)]
    return _store(key, out)


# ---- the timeline (T7.24) ----------------------------------------------------------------------------

BUCKETS = {"15m": timedelta(minutes=15), "1h": timedelta(hours=1), "1d": timedelta(days=1)}
MAX_BUCKETS = 2000
ORIGIN = datetime(2000, 1, 1, tzinfo=UTC)   # buckets start on the quarter hour, the hour, midnight UTC


def bin_start(t: datetime, size: timedelta) -> datetime:
    return ORIGIN + ((t - ORIGIN) // size) * size


@router.get("/analysis/timeline", operation_id="getFaultTimeline")
async def timeline(request: Request, p: Principal = Depends(permit("analysis.read")),
                   bucket: Annotated[Literal["15m", "1h", "1d"], Query()] = "1h",
                   from_: Annotated[datetime | None, Query(alias="from")] = None,
                   to: Annotated[datetime | None, Query()] = None,
                   storm: Annotated[str | None, Query(pattern=STM)] = None,
                   hazard: Annotated[str | None, Query(pattern=HAZARD)] = None) -> dict[str, Any]:
    """Faults filed per bucket, by hazard type and by severity, for the histogram the map is brushed with.
    The same faults and filters as the hotspots. Every bucket from the window's start to its end is listed,
    empty ones too, so the histogram has no gaps: from `from` (or the window's first day, or the first fault
    with only a storm) to `to` (or now). 422 `too_many_buckets` past 2000: a wider bucket or a narrower window."""
    window = _window(from_, to, storm)
    args = {**window, "storm": storm, "hazard": hazard}
    size = BUCKETS[bucket]
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            f"""SELECT date_bin(%(size)s, f.created_at, %(origin)s) AS t, f.hazard_type, f.severity, count(*)::int AS n
                FROM app.hazard_flag f WHERE {WHERE} GROUP BY 1, 2, 3""",
            {**args, "size": size, "origin": ORIGIN})).fetchall()
        now = (await (await conn.execute("SELECT now() AS t")).fetchone())["t"]
    starts = [r["t"] for r in rows]
    lo = (window["from"] if window["from"] is not None
          else now - timedelta(days=window["days"]) if window["days"] is not None
          else min(starts, default=None))
    hi = window["to"] - timedelta(microseconds=1) if window["to"] is not None else max([now, *starts])
    buckets: list[dict[str, Any]] = []
    if lo is not None and lo <= hi:
        first, last = bin_start(lo, size), bin_start(hi, size)
        n = (last - first) // size + 1
        if n > MAX_BUCKETS:
            raise ApiError(422, "too_many_buckets", f"{n} buckets of {bucket}: use a wider bucket or a narrower "
                                                    f"window (at most {MAX_BUCKETS})")
        index = {}
        for i in range(n):
            start = first + i * size
            index[start] = i
            buckets.append({"from": start.isoformat(), "to": (start + size).isoformat(), "total": 0,
                            "by_type": {}, "by_severity": {}})
        for r in rows:
            b = buckets[index[r["t"]]]
            b["total"] += r["n"]
            b["by_type"][r["hazard_type"]] = b["by_type"].get(r["hazard_type"], 0) + r["n"]
            b["by_severity"][r["severity"]] = b["by_severity"].get(r["severity"], 0) + r["n"]
    return {"bucket": bucket, "bucket_s": int(size.total_seconds()),
            "filters": {"from": window["from"].isoformat() if window["from"] else None,
                        "to": window["to"].isoformat() if window["to"] else None, "days": window["days"],
                        "storm": storm, "hazard": hazard},
            "total": sum(r["n"] for r in rows), "types": sorted({r["hazard_type"] for r in rows}),
            "buckets": buckets}
