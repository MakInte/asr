"""Vector tiles under RLS and the offline basemap (plan 4.1). Synthetic data in org W; each run tags its rows."""

from __future__ import annotations

import json
import math
import os
import random
import statistics
import time
import uuid

import pytest
from fastapi.testclient import TestClient

from fieldvoice_api.auth import StaticKeySource
from fieldvoice_api.main import create_app

from .conftest import Caller, jwks, make_settings, open_body, ulid
from .test_operations import org_w  # noqa: F401  (fixture)
from .test_reports import conforms


# ---- a minimal Mapbox Vector Tile reader (protobuf wire format), enough for layer names and attributes ----

def _varint(b: bytes, i: int) -> tuple[int, int]:
    n = shift = 0
    while True:
        c = b[i]
        i += 1
        n |= (c & 0x7F) << shift
        shift += 7
        if not c & 0x80:
            return n, i


def _fields(b: bytes):
    i = 0
    while i < len(b):
        key, i = _varint(b, i)
        no, wt = key >> 3, key & 7
        if wt == 0:
            v, i = _varint(b, i)
        elif wt == 2:
            n, i = _varint(b, i)
            v, i = b[i:i + n], i + n
        elif wt == 1:
            v, i = b[i:i + 8], i + 8
        elif wt == 5:
            v, i = b[i:i + 4], i + 4
        else:
            raise ValueError(wt)
        yield no, wt, v


def _value(b: bytes):
    import struct
    for no, _, v in _fields(b):
        if no == 1:
            return v.decode()
        if no == 2:
            return struct.unpack("<f", v)[0]
        if no == 3:
            return struct.unpack("<d", v)[0]
        if no in (4, 5):
            return v
        if no == 6:
            return (v >> 1) ^ -(v & 1)
        if no == 7:
            return bool(v)
    return None


def decode(tile: bytes) -> dict[str, list[dict]]:
    """{layer name: [feature attributes]}"""
    out: dict[str, list[dict]] = {}
    for no, _, layer in _fields(tile):
        if no != 3:
            continue
        name, keys, values, feats = None, [], [], []
        for lno, _, v in _fields(layer):
            if lno == 1:
                name = v.decode()
            elif lno == 3:
                keys.append(v.decode())
            elif lno == 4:
                values.append(_value(v))
            elif lno == 2:
                feats.append(v)
        rows = []
        for f in feats:
            tags = []
            for fno, wt, v in _fields(f):
                if fno == 2:
                    j = 0
                    while j < len(v):
                        t, j = _varint(v, j)
                        tags.append(t)
            rows.append({keys[tags[k]]: values[tags[k + 1]] for k in range(0, len(tags), 2)})
        out[name] = rows
    return out


def tile_of(lon: float, lat: float, z: int) -> tuple[int, int]:
    n = 2 ** z
    x = int((lon + 180) / 360 * n)
    y = int((1 - math.asinh(math.tan(math.radians(lat))) / math.pi) / 2 * n)
    return x, y


LON, LAT = -96.80, 32.78


@pytest.fixture
def tag():
    return uuid.uuid4().hex[:8]


def get(client, c, layer, z, lon=LON, lat=LAT, headers=None):
    x, y = tile_of(lon, lat, z)
    return client.get(f"/api/v1/tiles/{layer}/{z}/{x}/{y}.mvt", headers=headers or c.read)


def test_tiles_carry_what_the_caller_may_see(client, org_w, superuser, tag):
    org = str(org_w)
    asset = superuser.execute(
        "INSERT INTO app.asset (org_id, source, external_id, asset_type, name, geom) VALUES (%s, 'gis', %s, 'pole', "
        "%s, ST_GeomFromText(%s, 4326)::geography) RETURNING id",
        (org, f"P-{tag}", f"Pole {tag}", f"POINT({LON} {LAT})")).fetchone()[0]
    superuser.execute("INSERT INTO app.critical_load (org_id, category, name, geom, source, source_date, external_id, "
                      "restricted) VALUES (%s, 'critical_care', %s, %s, 'cis', '2026-12-01', %s, true)",
                      (org, f"Home {tag}", f"SRID=4326;POINT({LON + 0.0005} {LAT})", f"CC-{tag}"))
    sup, worker = Caller(client, "W", ("supervisor",)), Caller(client, "W")

    r = get(client, worker, "assets", 15)
    assert r.status_code == 200 and r.headers["content-type"] == "application/vnd.mapbox-vector-tile"
    assert r.headers["cache-control"].startswith("private")
    assert asset in [f["id"] for f in decode(r.content)["assets"]]
    feature = next(f for f in decode(r.content)["assets"] if f["id"] == asset)
    assert (feature["asset_type"], feature["name"], feature["source"]) == ("pole", f"Pole {tag}", "gis")
    assert get(client, worker, "assets", 15, headers={**worker.read, "If-None-Match": r.headers["etag"]}).status_code == 304
    assert asset not in [f["id"] for f in decode(get(client, worker, "assets", 15, lon=LON + 2).content).get("assets", [])]
    assert get(client, worker, "assets", 9).content == b""          # below the layer's minzoom

    def names(c):
        return [f["name"] for f in decode(get(client, c, "critical_loads", 14).content).get("critical_loads", [])]
    assert f"Home {tag}" in names(sup) and f"Home {tag}" not in names(worker)   # restricted: RLS

    assert get(client, worker, "customer_counts", 12).status_code == 403
    assert client.get("/api/v1/tiles/nothing/1/0/0.mvt", headers=worker.read).status_code == 404
    assert client.get("/api/v1/tiles/assets/3/8/0.mvt", headers=worker.read).status_code == 400
    assert client.get("/api/v1/tiles/assets/23/0/0.mvt", headers=worker.read).status_code == 400

    listing = client.get("/api/v1/tiles", headers=worker.read).json()
    conforms(listing, "TileLayers")
    ids = [x["id"] for x in listing["layers"]]
    assert "assets" in ids and "customer_counts" not in ids and listing["basemap"] is None
    assert "customer_counts" in [x["id"] for x in client.get("/api/v1/tiles", headers=sup.read).json()["layers"]]


def test_faults_alerts_and_weather_tiles(client, org_w, superuser, tag):
    sup = Caller(client, "W", ("supervisor",))
    alert = client.post("/api/v1/crew-alerts", headers=sup.read,
                        json={"alert_type": "flooding", "point": {"type": "Point", "coordinates": [LON, LAT]}})
    assert alert.status_code == 201, alert.text
    assert alert.json()["id"] in [f["id"] for f in decode(get(client, sup, "crew_alerts", 13).content)["crew_alerts"]]

    wx = client.post("/api/v1/weather-layers", headers=sup.read, json={
        "name": "Rain", "kind": "rain", "source": f"manual-{tag}", "issued_at": "2026-12-18T00:00:00Z",
        "features": {"type": "FeatureCollection", "features": [{"type": "Feature", "properties": {"inches": 2.5},
                     "geometry": {"type": "Polygon", "coordinates": [[[LON - 1, LAT - 1], [LON + 1, LAT - 1],
                                                                      [LON + 1, LAT + 1], [LON - 1, LAT + 1],
                                                                      [LON - 1, LAT - 1]]]}}]}}).json()
    for z in (0, 2, 4, 8):   # no box below zoom 3, a densified one from 3
        rows = decode(get(client, sup, "weather", z).content)["weather"]
        mine = [f for f in rows if f["layer_id"] == wx["id"]]
        assert mine and mine[0]["kind"] == "rain" and mine[0]["inches"] == 2.5, z
        assert mine[0]["layer_name"] == "Rain"   # what the map writes when the feed gives no event name
    client.delete(f"/api/v1/weather-layers/{wx['id']}", headers=sup.read)
    assert wx["id"] not in [f["layer_id"] for f in decode(get(client, sup, "weather", 4).content).get("weather", [])]

    # A fault carries when it was filed, for the console's timeline brush (T7.36).
    fault = client.post("/api/v1/hazard-flags", headers={**sup.read, "Idempotency-Key": str(uuid.uuid4())},
                        json={"hazard_type": "wire_down", "severity": "high", "confirm_new": True,
                              "point": {"type": "Point", "coordinates": [LON, LAT]}})
    assert fault.status_code == 201, fault.text
    feature = next(f for f in decode(get(client, sup, "faults", 13).content)["faults"] if f["id"] == fault.json()["id"])
    assert feature["created_at"] == fault.json()["created_at"].replace("+00:00", "Z")[:19] + "Z"

    # Tiles on the edges of the world (the margin crosses ±180° and the poles' cut-off) still render.
    for z, x, y in ((5, 0, 0), (5, 31, 31), (3, 0, 7)):
        assert client.get(f"/api/v1/tiles/faults/{z}/{x}/{y}.mvt", headers=sup.read).status_code == 200


def test_report_clouds_are_valid_rings_with_their_probability(client, org_w, superuser, tag):
    """T7.29: two features per report, 95 % first, as valid polygons; bad or missing regions give none."""
    from fieldvoice_api import clouds

    worker, other, sup = Caller(client, "W"), Caller(client, "W"), Caller(client, "W", ("supervisor",))
    device = worker.enrol()
    reports = []
    for _ in range(4):
        sid = ulid()
        body = open_body(sid, device, urgent=True, user_id=worker.sub)
        assert client.put(f"/api/v1/sessions/{sid}", headers=worker.upload, json=body).status_code == 201
        reports.append(superuser.execute("SELECT id FROM app.report WHERE session_id = %s AND placeholder",
                                         (sid,)).fetchone()[0])
    # Driving north at 15 m/s past (LON, LAT), "two spans behind me": a band along the road, south of the fix.
    kx = 111_320 * math.cos(math.radians(LAT))
    drive = [{"t_mono_ns": (1000 - k) * 10**9, "lon": LON, "lat": LAT - 15 * k / 111_320, "accuracy_m": 5.0,
              "speed_mps": 15.0, "bearing_deg": 0.0} for k in range(120, -1, -2)]
    cloud = clouds.resolve(drive, 1000 * 10**9, ["two spans behind me"])
    still = clouds.resolve([{"t_mono_ns": 999 * 10**9, "lon": LON + 50 / kx, "lat": LAT, "accuracy_m": 8.0}],
                           1000 * 10**9, [])
    assert (cloud["verdict"], still["verdict"]) == ("cloud", "pin")
    bowtie = {"type": "Polygon", "coordinates": [[[LON, LAT], [LON + 0.001, LAT + 0.001], [LON + 0.001, LAT],
                                                  [LON, LAT + 0.001], [LON, LAT]]]}
    for rid, loc in zip(reports, (cloud, still, {**still, "region95": {"type": "Polygon", "coordinates": [[[1, 2]]]},
                                                 "region68": bowtie},
                                  {"verdict": "pin", "point": still["point"], "radius68_m": 0})):
        superuser.execute("UPDATE app.report SET body = jsonb_set(body, '{location}', %s::jsonb) WHERE id = %s",
                          (json.dumps(loc), rid))
    rows = {r[0]: r[1:] for r in superuser.execute(
        "SELECT id, ST_IsValid(cloud68::geometry), ST_IsValid(cloud95::geometry), "
        "ST_Area(ST_Difference(cloud68::geometry, cloud95::geometry)::geography) / ST_Area(cloud68), "
        "ST_Area(cloud95) FROM app.report WHERE id = ANY(%s)", (reports,))}
    a, b, c, d = (rows[r] for r in reports)
    assert a[:2] == (True, True) and a[2] < 0.01 and b[:2] == (True, True)
    assert c[0] is True and c[1] is None   # the bow tie is repaired; the broken ring is dropped, the write is not
    assert d == (None, None, None, None)   # moved by hand: no regions
    assert a[3] == pytest.approx(math.pi * cloud["radius95_m"] ** 2, rel=0.05)

    def features(caller, z=14):
        return [f for f in decode(get(client, caller, "report_clouds", z, lat=LAT - 0.0005).content)
                .get("report_clouds", []) if f["report_id"] in reports]

    mine = features(worker)
    assert [(f["report_id"], f["probability"]) for f in mine if f["report_id"] == reports[0]] == [
        (reports[0], 0.95), (reports[0], 0.68)]
    first = mine[0]
    assert (first["verdict"], first["severity"], first["urgent"]) == ("cloud", "high", True)
    assert first["created_at"].endswith("Z") and first["report_type"]
    assert {f["report_id"] for f in mine} == set(reports[:2]) and len(mine) == 4   # c: no 95 % ring, no cloud
    assert features(other) == []                       # a field worker sees only their own (RLS)
    assert len(features(sup)) == 4
    assert get(client, sup, "report_clouds", 5).content == b""   # below minzoom 6
    assert "report_clouds" in [x["id"] for x in client.get("/api/v1/tiles", headers=worker.read).json()["layers"]]

    superuser.execute("UPDATE app.report SET review_state = 'withdrawn' WHERE id = %s", (reports[1],))
    superuser.execute("UPDATE app.report SET created_at = now() - interval '8 days' WHERE id = %s", (reports[2],))
    assert {f["report_id"] for f in features(sup)} == {reports[0]}
    superuser.execute("DELETE FROM jobs.procrastinate_jobs WHERE args->>'session_id' IN "
                      "(SELECT session_id FROM app.report WHERE id = ANY(%s))", (reports,))


def test_reports_layer_has_verification_fault_and_group(client, pg, store, org_w, superuser, tag):
    """T7.30: a report at its point with its check's state, the fault it filed and that fault's group."""
    from .test_crewalerts import run_fast_path

    worker, other, sup = Caller(client, "W"), Caller(client, "W"), Caller(client, "W", ("supervisor",))
    device = worker.enrol()
    sids, reports = [], []
    for i in range(3):
        sid = ulid()
        body = open_body(sid, device, urgent=True, user_id=worker.sub)
        assert client.put(f"/api/v1/sessions/{sid}", headers=worker.upload, json=body).status_code == 201
        rid = superuser.execute("SELECT id FROM app.report WHERE session_id = %s AND placeholder", (sid,)).fetchone()[0]
        if i < 2:   # the third stays unplaced: no point, not on the map
            pin = {"verdict": "pin", "point": {"type": "Point", "coordinates": [LON + i * 0.001, LAT]}, "radius68_m": 8}
            superuser.execute("UPDATE app.report SET body = jsonb_set(body, '{location}', %s::jsonb) WHERE id = %s",
                              (json.dumps(pin), rid))
        sids.append(sid)
        reports.append(rid)
    run_fast_path(pg, store, org_w, sids[0])
    flag = superuser.execute("SELECT id FROM app.hazard_flag WHERE report_id = %s", (reports[0],)).fetchone()[0]
    group = superuser.execute("INSERT INTO app.fault_group (org_id, primary_flag_id, state) VALUES (%s, %s, 'auto') "
                              "RETURNING id", (str(org_w), flag)).fetchone()[0]
    superuser.execute("UPDATE app.hazard_flag SET group_id = %s WHERE id = %s", (group, flag))
    superuser.execute("INSERT INTO app.session_verification (org_id, session_id, user_id, due_at) "
                      "SELECT org_id, session_id, user_id, now() + interval '2 minutes' FROM app.report WHERE id = %s",
                      (reports[1],))

    def features(caller):
        return {f["id"]: f for f in decode(get(client, caller, "reports", 13).content).get("reports", [])
                if f["id"] in reports}

    mine = features(worker)
    assert set(mine) == set(reports[:2])
    a, b = mine[reports[0]], mine[reports[1]]
    assert (a["fault_id"], a["fault_status"], a["group_id"], a["group_primary"]) == (flag, "reported", group, True)
    assert (a["verification"], a["urgent"], a["placeholder"], a["verdict"]) == ("not_required", True, True, "pin")
    assert a["review_state"] and a["severity"] and a["report_type"] and a["created_at"].endswith("Z")
    assert b["verification"] == "awaiting" and "fault_id" not in b and "group_id" not in b   # NULLs are left out
    assert features(other) == {} and set(features(sup)) == set(reports[:2])

    superuser.execute("UPDATE app.session_verification SET mode = 'timeout', submitted_at = now() "
                      "WHERE session_id = %s", (sids[1],))
    superuser.execute("UPDATE app.fault_group SET dissolved_at = now() WHERE id = %s", (group,))
    mine = features(worker)
    assert mine[reports[1]]["verification"] == "timed_out" and "group_id" not in mine[reports[0]]
    superuser.execute("UPDATE app.report SET review_state = 'withdrawn' WHERE id = %s", (reports[1],))
    assert set(features(sup)) == {reports[0]}
    superuser.execute("DELETE FROM jobs.procrastinate_jobs WHERE args->>'session_id' = ANY(%s)", (sids,))


def test_basemap_is_a_local_file_read_in_ranges(pg, store, org_w, tmp_path):
    path = tmp_path / "basemap.pmtiles"
    path.write_bytes(b"PMTiles" + bytes(range(256)) * 4)
    app = create_app(make_settings(pg, basemap_path=str(path)), store=store, keys=StaticKeySource(jwks()))
    with TestClient(app) as c:
        worker = Caller(c, "W")
        assert c.get("/api/v1/tiles", headers=worker.read).json()["basemap"]["bytes"] == path.stat().st_size
        r = c.get("/api/v1/basemap.pmtiles", headers={**worker.read, "Range": "bytes=0-6"})
        assert (r.status_code, r.content) == (206, b"PMTiles")
        assert c.get("/api/v1/basemap.pmtiles").status_code == 401
        # The phone keeps a copy (T8.3): an unchanged archive is 304, and a broken download resumes.
        tag = r.headers["etag"]
        assert c.get("/api/v1/basemap.pmtiles", headers={**worker.read, "If-None-Match": tag}).status_code == 304
        r = c.get("/api/v1/basemap.pmtiles", headers={**worker.read, "Range": "bytes=7-", "If-Range": tag})
        assert (r.status_code, r.content) == (206, path.read_bytes()[7:])
        r = c.get("/api/v1/basemap.pmtiles", headers={**worker.read, "Range": "bytes=7-", "If-Range": '"old"'})
        assert (r.status_code, r.content) == (200, path.read_bytes())


def test_bbox_queries_use_the_spatial_index_under_rls(pg, org_w):
    """`&&` must be LEAKPROOF (sql/bootstrap.sql), or RLS keeps it out of the index and a tile reads the whole org."""
    import psycopg
    with psycopg.connect(pg["app"]) as conn:
        conn.execute("SELECT set_config('app.org_id', %s, true)", (str(org_w),))
        conn.execute("SET LOCAL enable_seqscan = off")
        plan = "\n".join(r[0] for r in conn.execute(
            "EXPLAIN SELECT id FROM app.asset WHERE geom && ST_MakeEnvelope(-97, 32, -96, 33, 4326)::geography"))
    assert "asset_geom" in plan, plan

# ---- measurement (plan 4.1): tile latency over 100 000 assets ---------------------------------------------

@pytest.mark.skipif(not os.environ.get("FV_MEASURE"), reason="a measurement: FV_MEASURE=1 to run it")
def test_measure_tiles_over_100k_assets(client, org_w, superuser, tag):
    """Synthetic: 100 000 poles on a 1° x 1° grid (about 316 x 316, 350 m apart), away from the other tests'
    data, removed afterwards. Times getTile end to end (auth, RLS, ST_AsMVT) at zooms 11 to 15."""
    n, lon0, lat0 = 100_000, -101.0, 40.0
    side = math.ceil(math.sqrt(n))
    superuser.execute(
        "INSERT INTO app.asset (org_id, source, external_id, asset_type, name, geom) "
        "SELECT %s, 'measure', %s || i, 'pole', 'Pole ' || i, "
        "ST_SetSRID(ST_MakePoint(%s + (i %% %s)::float8 / %s, %s + (i / %s)::float8 / %s), 4326)::geography "
        "FROM generate_series(0, %s - 1) i",
        (str(org_w), f"M-{tag}-", lon0, side, side, lat0, side, side, n))
    superuser.execute("ANALYZE app.asset")
    worker, rng, out = Caller(client, "W"), random.Random(7), {}
    try:
        for z in (11, 12, 13, 14, 15):
            times, sizes, counts = [], [], []
            for _ in range(30):
                x, y = tile_of(lon0 + rng.uniform(0.05, 0.95), lat0 + rng.uniform(0.05, 0.95), z)
                t = time.perf_counter()
                r = client.get(f"/api/v1/tiles/assets/{z}/{x}/{y}.mvt", headers=worker.read)
                times.append((time.perf_counter() - t) * 1000)
                assert r.status_code == 200
                sizes.append(len(r.content))
                counts.append(len(decode(r.content).get("assets", [])))
            times.sort()
            out[z] = {"tiles": len(times), "p50_ms": round(statistics.median(times), 1),
                      "p95_ms": round(times[int(0.95 * len(times)) - 1], 1), "max_ms": round(times[-1], 1),
                      "median_features": int(statistics.median(counts)), "median_bytes": int(statistics.median(sizes))}
    finally:
        superuser.execute("DELETE FROM app.asset WHERE org_id = %s AND source = 'measure' AND external_id LIKE %s",
                          (str(org_w), f"M-{tag}-%"))
    print(json.dumps({"assets": n, "zooms": out}))
    assert out[15]["median_features"] > 0
