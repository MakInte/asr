# Vector tile latency over 100 000 assets (plan 4.1)

`result.json` is the measured run of `test_measure_tiles_over_100k_assets` in `services/api/tests/test_tiles.py`:

    FV_MEASURE=1 FV_TEST_PG_URL=... uv run pytest -s services/api/tests/test_tiles.py -k measure

The data is **synthetic**: 100 000 poles on a 1° × 1° grid (about 316 × 316 points, 350 m apart), inserted for
the run and deleted after it. For each zoom from 11 (the assets layer's minzoom) to 15 it requests 30 random
tiles inside the grid as a field worker and times `GET /api/v1/tiles/assets/{z}/{x}/{y}.mvt` end to end: token
check, RLS, `ST_AsMVT`, response. ETags are not sent, so no request is a 304.

**The index fix.** The first run took about 270 ms at every zoom, even for a tile with 10 poles. Under RLS,
Postgres uses a qual as an index condition only if its function is LEAKPROOF, and PostGIS's `&&` on geography
is not marked so; every tile read all of the org's assets. `sql/bootstrap.sql` now marks
`geography_overlaps` LEAKPROOF (the API writes the SQL, so callers can't use it to probe hidden rows), a test
checks the plan uses `asset_geom`, and the API warns at start if a PostGIS upgrade has reset it.
`before_leakproof_fix_p50_ms` keeps the first run's medians. The fix applies to every `?bbox=` query too.

**What it is not.** The Postgres was `postgis/postgis:18-3.7`, an amd64 image run under emulation on an arm64
laptop (Apple M5 Pro) in a Docker VM with 2 CPUs and 2 GB, so it is slower than a native server. Requests went
through the in-process test client, not Caddy and TLS, one at a time: there is no concurrency figure. Points only;
lines and polygons, and the other layers, are untimed.
