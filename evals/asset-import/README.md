# Asset import time (plan 1.3)

The plan's target: 100 000 assets import in under 10 minutes on the dev box. `result.json` is the measured
run of `test_measure_a_100k_asset_import` in `services/api/tests/test_dataimport.py`:

    FV_MEASURE=1 FV_TEST_PG_URL=... uv run pytest -s services/api/tests/test_dataimport.py -k measure

The file is a **synthetic** CSV: one circuit and 99 999 poles under it, lat/lon columns, two attribute
columns. The run goes through `fieldvoice-admin import-assets`'s code path (read, stage with COPY, parse
geometry in PostGIS, upsert, link parents), then imports the same file again (every row unchanged).

**What it is not.** The Postgres was `postgis/postgis:18-3.7`, an amd64 image run under emulation on an
arm64 laptop (Apple M5 Pro) in a Docker VM with 2 CPUs and 2 GB, so it is slower than a native server.
It is CSV points only; Shapefile and File Geodatabase reading, lines and polygons are untimed. Real
utility exports also have more attribute columns.
