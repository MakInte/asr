"""Spatial trends: hotspots and density (Rscribe plan T7.23; analysis.py, the `fault_density` tile layer).
All synthetic. The Gi* statistic is checked against PySAL's esda when it is installed (a dev dependency)."""

from __future__ import annotations

import asyncio
import math
import uuid
from datetime import UTC, datetime, timedelta

import numpy as np
import pytest

from fieldvoice_api import admin, analysis
from fieldvoice_api.db import Database

from .conftest import ORG_CLAIMS, Caller
from .test_reports import conforms


def test_gi_star_matches_esda():
    esda = pytest.importorskip("esda")
    libpysal = pytest.importorskip("libpysal")
    rows, cols = 10, 12
    w = libpysal.weights.lat2W(rows, cols, rook=False)
    # Counts: z is the same; p differs where ties are many (see analysis.py), so only z is compared.
    y = np.random.default_rng(1).poisson(0.5, rows * cols).astype(float)
    y[[25, 26, 37, 38]] += 6
    g = esda.G_Local(y, w, transform="B", star=1, permutations=999, seed=5)
    z, p = analysis.gi_star(y, analysis.neighbours((rows, cols)))
    assert np.allclose(z, g.Zs)
    assert set(np.flatnonzero((p <= 0.05) & (z > 0))) >= {25, 26, 37, 38}
    # Continuous values, no ties: the permutation p-values agree up to the draws where they matter.
    y = np.random.default_rng(1).gamma(2.0, 1.0, rows * cols)
    y[[25, 26, 37, 38]] += 6
    g = esda.G_Local(y, w, transform="B", star=1, permutations=999, seed=5)
    z, p = analysis.gi_star(y, analysis.neighbours((rows, cols)))
    assert np.allclose(z, g.Zs)
    small = (p < 0.2) & (g.p_sim < 0.2)
    assert small.sum() >= 15 and np.abs(p - g.p_sim)[small].max() < 0.05
    assert ((p <= 0.05) == (g.p_sim <= 0.05)).mean() >= 0.95


def test_gi_star_finds_a_planted_cluster_and_is_repeatable():
    y = np.zeros(15 * 15)
    y[[7 * 15 + 7, 7 * 15 + 8, 8 * 15 + 7]] = [6, 5, 4]
    y[[0, 40, 200]] = 1
    z, p = analysis.gi_star(y, analysis.neighbours((15, 15)))
    cls = analysis.classify(z, p)
    assert cls[7 * 15 + 7] == "hot" and cls[0] == "ns"
    z2, p2 = analysis.gi_star(y, analysis.neighbours((15, 15)))
    assert (z == z2).all() and (p == p2).all()
    # Nothing varies: nothing to find.
    z, p = analysis.gi_star(np.ones(9), analysis.neighbours((3, 3)))
    assert (z == 0).all() and (p == 1).all()


def test_the_quartic_kernel_integrates_to_the_number_of_faults():
    pts = np.array([[0.0, 0.0], [300.0, 100.0], [-200.0, 50.0]])
    step = 20.0
    xs = np.arange(-1500, 1500, step) + step / 2
    centres = np.array([[x, y] for x in xs for y in xs])
    d = analysis.quartic_density(pts, centres, 600.0)
    assert math.isclose(d.sum() * (step / 1000) ** 2, 3.0, rel_tol=0.01)


def test_utm_zones():
    assert analysis.utm_srid(-112.0, 47.0) == 32612
    assert analysis.utm_srid(-100.0, 35.0) == 32614
    assert analysis.utm_srid(151.2, -33.9) == 32756


# ---- the routes ----------------------------------------------------------------------------------------

LON, LAT = -100.0, 35.0
DEG_M = 111_320.0


@pytest.fixture(scope="module")
def org_ana(pg):
    """An org of its own, so the grid holds only these faults."""
    slug = f"org-ana-{uuid.uuid4().hex[:8]}"
    ORG_CLAIMS["ANA"] = {slug: {"id": f"kc-{slug}"}}
    admin.seed_org(slug, "Org Ana", f"kc-{slug}", url=pg["migrate"])
    admin.require_dpop(slug, False, url=pg["migrate"])
    yield slug
    del ORG_CLAIMS["ANA"]


def file(c: Caller, lon: float, lat: float, hazard: str = "wire_down") -> dict:
    r = c.client.post("/api/v1/hazard-flags", headers=c.read, json={
        "hazard_type": hazard, "severity": "medium", "confirm_new": True,
        "point": {"type": "Point", "coordinates": [lon, lat]}})
    assert r.status_code == 201, r.text
    return r.json()


@pytest.fixture(scope="module")
def scene(client, org_ana):
    """8 faults within 100 m of one spot, and 12 alone across about 10 km."""
    w = Caller(client, org="ANA")
    m_lon = DEG_M * math.cos(math.radians(LAT))
    for k in range(8):
        file(w, LON + (k % 3) * 40 / m_lon, LAT + (k // 3) * 40 / DEG_M)
    rng = np.random.default_rng(7)
    for k in range(12):
        file(w, LON + float(rng.uniform(-5000, 5000)) / m_lon, LAT + float(rng.uniform(-5000, 5000)) / DEG_M,
             hazard="tree_on_line" if k == 0 else "wire_down")
    return {"worker": w, "disp": Caller(client, org="ANA", roles=("dispatcher",))}


def get(c: Caller, kind: str, **params):
    return c.client.get(f"/api/v1/analysis/{kind}", headers=c.read, params=params)


def test_hotspots_find_the_cluster(scene):
    r = get(scene["disp"], "hotspots")
    assert r.status_code == 200, r.text
    body = r.json()
    conforms(body, "Hotspots")
    assert body["crs"] == "EPSG:32614" and body["faults"] == 20 and body["cell_m"] == 500
    assert body["filters"]["days"] == 30
    # The cells holding the 8 are hot, and so may be their neighbours (Gi* scores a neighbourhood). A lone
    # fault among empty cells is never a hot spot: every hot cell's neighbourhood holds 2 faults or more.
    cells = [f["properties"] for f in body["features"]]
    count = {(c["col"], c["row"]): c["count"] for c in cells}
    busy = [k for k, n in count.items() if n >= 2]
    assert sum(count[k] for k in busy) == 8
    assert all(c["class"] == "hot" for c in cells if (c["col"], c["row"]) in busy)
    hood = lambda c: sum(count.get((c["col"] + dx, c["row"] + dy), 0) for dx in (-1, 0, 1) for dy in (-1, 0, 1))  # noqa: E731
    assert all(hood(c) >= 2 for c in cells if c["class"] == "hot")
    assert all(c["class"] == "ns" for c in cells if hood(c) == 1)
    assert sum(f["properties"]["count"] for f in body["features"]) == 20
    # The busiest cell is hot, and its polygon is about 500 m square, near the spot.
    top = max(body["features"], key=lambda f: f["properties"]["count"])
    assert top["properties"]["class"] == "hot"
    ring = top["geometry"]["coordinates"][0]
    lons, lats = [p[0] for p in ring], [p[1] for p in ring]
    assert abs((max(lats) - min(lats)) * DEG_M - 500) < 10 and abs(min(lons) - LON) < 0.01
    # Same data, same answer (from the cache).
    assert get(scene["disp"], "hotspots").json() == body


def test_hotspot_filters_and_limits(scene, client):
    d = scene["disp"]
    assert get(d, "hotspots", hazard="tree_on_line").json()["faults"] == 1
    future = (datetime.now(UTC) + timedelta(days=1)).isoformat()
    empty = get(d, "hotspots", **{"from": future}).json()
    assert empty["faults"] == 0 and empty["features"] == [] and empty["crs"] is None
    assert get(d, "hotspots", **{"from": future, "to": future}).status_code == 400
    r = get(d, "hotspots", cell_m=50)
    assert r.status_code == 422 and r.json()["code"] == "too_many_cells"
    assert get(d, "hotspots", cell_m=10).status_code == 400
    assert get(d, "hotspots", storm="stm_" + "0" * 32).json()["faults"] == 0
    # A new fault is a new data version.
    before = get(d, "hotspots").json()["data_version"]
    file(scene["worker"], LON + 0.02, LAT)
    assert get(d, "hotspots").json()["data_version"] != before


def test_who_may_read_the_analysis(scene, client):
    assert get(scene["worker"], "hotspots").status_code == 403
    for role in ("dispatcher", "supervisor", "admin", "auditor"):
        assert get(Caller(client, org="ANA", roles=(role,)), "density").status_code == 200, role


def test_density_peaks_at_the_cluster_and_sums_to_the_faults(scene):
    r = get(scene["disp"], "density", cell_m=100, bandwidth_m=600, to=datetime.now(UTC).isoformat())
    assert r.status_code == 200, r.text
    body = r.json()
    conforms(body, "FaultDensity")
    total = sum(f["properties"]["density"] for f in body["features"]) * (100 / 1000) ** 2
    assert math.isclose(total, body["faults"], rel_tol=0.03)
    top = max(body["features"], key=lambda f: f["properties"]["density"])
    ring = top["geometry"]["coordinates"][0]
    assert abs(sum(p[0] for p in ring[:4]) / 4 - LON) < 0.003 and abs(sum(p[1] for p in ring[:4]) / 4 - LAT) < 0.003


def tile_of(lon: float, lat: float, z: int) -> tuple[int, int]:
    n = 2 ** z
    x = int((lon + 180) / 360 * n)
    y = int((1 - math.asinh(math.tan(math.radians(lat))) / math.pi) / 2 * n)
    return x, y


def test_the_density_tile_layer(scene, client):
    d, w = scene["disp"], scene["worker"]
    layers = {x["id"] for x in client.get("/api/v1/tiles", headers=d.read).json()["layers"]}
    assert "fault_density" in layers
    assert "fault_density" not in {x["id"] for x in client.get("/api/v1/tiles", headers=w.read).json()["layers"]}
    x, y = tile_of(LON, LAT, 12)
    r = client.get(f"/api/v1/tiles/fault_density/12/{x}/{y}.mvt", headers=d.read)
    assert r.status_code == 200 and len(r.content) > 0
    assert client.get(f"/api/v1/tiles/fault_density/12/{x}/{y}.mvt", headers=w.read).status_code == 403
    assert client.get(f"/api/v1/tiles/fault_density/4/{x >> 8}/{y >> 8}.mvt", headers=d.read).content == b""


def test_transactions_run_without_jit(pg):
    """Compiling a PostGIS query takes longer than running it (db.SET_CTX_SQL)."""
    async def jit():
        db = Database(pg["app"])
        await db.open()
        try:
            async with db.tx() as conn:
                return (await (await conn.execute("SHOW jit")).fetchone())["jit"]
        finally:
            await db.close()

    assert asyncio.run(jit()) == "off"


# ---- the timeline (T7.24) ------------------------------------------------------------------------------


def test_the_timeline_counts_by_type_and_severity_with_no_gaps(scene, client):
    d = scene["disp"]
    r = get(d, "timeline")
    assert r.status_code == 200, r.text
    body = r.json()
    conforms(body, "FaultTimeline")
    assert body["bucket"] == "1h" and body["bucket_s"] == 3600 and body["filters"]["days"] == 30
    n = body["total"]
    assert n >= 20 and sum(b["total"] for b in body["buckets"]) == n
    assert body["types"] == ["tree_on_line", "wire_down"]
    assert sum(sum(b["by_type"].values()) for b in body["buckets"]) == n
    assert sum(b["by_severity"].get("medium", 0) for b in body["buckets"]) == n
    assert 30 * 24 <= len(body["buckets"]) <= 30 * 24 + 1
    starts = [datetime.fromisoformat(b["from"]) for b in body["buckets"]]
    assert all(b - a == timedelta(hours=1) for a, b in zip(starts, starts[1:])) and starts[0].minute == 0
    assert body["buckets"][-1]["total"] + body["buckets"][-2]["total"] == n     # all filed just now

    since = (datetime.now(UTC) - timedelta(hours=1)).isoformat()
    r = get(d, "timeline", bucket="15m", **{"from": since}).json()
    assert 4 <= len(r["buckets"]) <= 6 and r["total"] == n and r["filters"]["days"] is None
    assert get(d, "timeline", bucket="1d", hazard="tree_on_line").json()["total"] == 1
    empty = get(d, "timeline", storm="stm_" + "0" * 32).json()
    assert empty["total"] == 0 and empty["buckets"] == []
    r = get(d, "timeline", bucket="15m")
    assert r.status_code == 422 and r.json()["code"] == "too_many_buckets"
    assert get(d, "timeline", bucket="5m").status_code == 400
    assert get(scene["worker"], "timeline").status_code == 403
