"""Map layers (plan 4.6): weather overlays from a manual upload, customer counts, and the layer catalogue.
All data here is synthetic. Runs in org W; each run tags its sources so earlier runs' rows don't matter."""

from __future__ import annotations

import uuid

import pytest

from .conftest import Caller
from .test_operations import org_w  # noqa: F401  (fixture)
from .test_reports import conforms

LON, LAT = -97.31, 32.72


def square(x: float, y: float, d: float = 0.01) -> dict:
    return {"type": "Polygon", "coordinates": [[[x, y], [x + d, y], [x + d, y + d], [x, y + d], [x, y]]]}


def layer_body(tag: str, **over) -> dict:
    body = {"name": "High wind warning", "kind": "warning_area", "source": f"nws-manual-{tag}",
            "issued_at": "2026-12-18T14:00:00Z", "valid_from": "2026-12-18T15:00:00Z",
            "valid_to": "2026-12-19T03:00:00Z",
            "features": {"type": "FeatureCollection", "features": [
                {"type": "Feature", "geometry": square(LON, LAT), "properties": {"gust_mph": 70, "label": "A"}},
                {"type": "Feature", "geometry": {"type": "LineString", "coordinates": [[LON, LAT], [LON + 0.5, LAT + 0.5]]},
                 "properties": None}]}}
    body.update(over)
    return body


@pytest.fixture
def tag():
    return uuid.uuid4().hex[:8]


def test_weather_layers_are_imported_by_hand_drawn_and_retired(client, org_w, superuser, tag):
    sup, worker = Caller(client, "W", ("supervisor",)), Caller(client, "W")
    assert client.post("/api/v1/weather-layers", headers=worker.read, json=layer_body(tag)).status_code == 403

    r = client.post("/api/v1/weather-layers", headers=sup.read, json=layer_body(tag))
    assert r.status_code == 201, r.text
    wx = r.json()
    conforms(wx, "WeatherLayer")
    assert (wx["feature_count"], wx["kind"], wx["source"], wx["retired_at"]) == (2, "warning_area", f"nws-manual-{tag}", None)
    assert superuser.execute("SELECT detail->>'features' FROM app.audit_event WHERE action = 'weather.imported' "
                             "AND subject = %s", (wx["id"],)).fetchone() == ("2",)

    assert wx["id"] in [x["id"] for x in client.get("/api/v1/weather-layers", headers=worker.read).json()["layers"]]
    fc = client.get(f"/api/v1/weather-layers/{wx['id']}", headers=worker.read).json()
    assert fc["type"] == "FeatureCollection" and fc["layer"]["id"] == wx["id"]
    assert [f["geometry"]["type"] for f in fc["features"]] == ["Polygon", "LineString"]
    assert fc["features"][0]["properties"] == {"gust_mph": 70, "label": "A"} and fc["features"][1]["properties"] == {}
    away = client.get(f"/api/v1/weather-layers/{wx['id']}", headers=worker.read, params={"bbox": "10,10,11,11"})
    assert away.json()["features"] == []

    listing = client.get("/api/v1/layers", headers=worker.read).json()
    conforms(listing, "LayerCatalogue")
    catalogue = {x["id"]: x for x in listing["layers"]}
    assert catalogue[wx["id"]]["group"] == "weather" and catalogue[wx["id"]]["count"] == 2
    assert catalogue[wx["id"]]["sources"] == [{"source": f"nws-manual-{tag}", "as_of": wx["issued_at"], "count": 2}]

    assert client.delete(f"/api/v1/weather-layers/{wx['id']}", headers=worker.read).status_code == 403
    gone = client.delete(f"/api/v1/weather-layers/{wx['id']}", headers=sup.read)
    assert gone.status_code == 200 and gone.json()["retired_at"]
    again = client.delete(f"/api/v1/weather-layers/{wx['id']}", headers=sup.read)
    assert again.json()["retired_at"] == gone.json()["retired_at"]
    assert superuser.execute("SELECT count(*) FROM app.audit_event WHERE action = 'weather.retired' AND subject = %s",
                             (wx["id"],)).fetchone() == (1,)
    assert wx["id"] not in [x["id"] for x in client.get("/api/v1/weather-layers", headers=worker.read).json()["layers"]]
    assert wx["id"] in [x["id"] for x in client.get("/api/v1/weather-layers", headers=worker.read,
                                                    params={"include_retired": True}).json()["layers"]]
    assert wx["id"] not in {x["id"] for x in client.get("/api/v1/layers", headers=worker.read).json()["layers"]}
    assert client.get(f"/api/v1/weather-layers/{wx['id']}", headers=worker.read).status_code == 200
    assert client.get(f"/api/v1/weather-layers/wx_{'0' * 32}", headers=worker.read).status_code == 404


@pytest.mark.parametrize("change, where", [
    ({"geometry": {"type": "Polygon", "coordinates": [[[0, 0], [1, 1], [1, 0], [0, 1], [0, 0]]]}}, "invalid geometry"),
    ({"geometry": {"type": "Point", "coordinates": [200, 10]}}, "out of range"),
    ({"geometry": {"type": "Point", "coordinates": [[1, 2]]}}, "2 or 3 numbers"),
    ({"geometry": {"type": "GeometryCollection", "geometries": []}}, "geometry type"),
    ({"properties": {"nested": {"a": 1}}}, "property 'nested'"),
    ({"type": "Thing"}, "not a Feature"),
])
def test_bad_features_are_refused_with_where(client, org_w, tag, change, where):
    sup = Caller(client, "W", ("admin",))
    body = layer_body(tag)
    body["features"]["features"][0].update(change)
    r = client.post("/api/v1/weather-layers", headers=sup.read, json=body)
    assert (r.status_code, r.json()["code"]) == (422, "invalid_features"), r.text
    assert "features[0]" in r.json()["detail"] and where in r.json()["detail"]


def test_a_layer_needs_features_and_a_sane_period(client, org_w, tag):
    sup = Caller(client, "W", ("supervisor",))
    empty = layer_body(tag, features={"type": "FeatureCollection", "features": []})
    assert client.post("/api/v1/weather-layers", headers=sup.read, json=empty).json()["code"] == "invalid_features"
    backwards = layer_body(tag, valid_to="2026-12-18T00:00:00Z")
    assert client.post("/api/v1/weather-layers", headers=sup.read, json=backwards).status_code == 422
    naive = layer_body(tag, issued_at="2026-12-18T14:00:00")
    assert client.post("/api/v1/weather-layers", headers=sup.read, json=naive).status_code in (400, 422)
    storm = layer_body(tag, storm_event_id=f"stm_{'0' * 32}")
    assert client.post("/api/v1/weather-layers", headers=sup.read, json=storm).json()["code"] == "unknown_storm_event"


def test_customer_counts_and_prisons_are_layers_with_their_sources(client, org_w, superuser, tag):
    org = str(org_w)
    asset = superuser.execute(
        "INSERT INTO app.asset (org_id, source, external_id, asset_type, name, geom) VALUES (%s, 'gis', %s, 'circuit', "
        "'Feeder 12', ST_GeomFromText(%s, 4326)::geography) RETURNING id",
        (org, f"F12-{tag}", f"LINESTRING({LON} {LAT}, {LON + 0.02} {LAT})")).fetchone()[0]
    superuser.execute("INSERT INTO app.customer_count (org_id, asset_id, customers, as_of, source) "
                      "VALUES (%s, %s, 1850, '2026-12-01', %s)", (org, asset, f"cis-{tag}"))
    superuser.execute("INSERT INTO app.critical_load (org_id, category, name, geom, source, source_date, external_id) "
                      "VALUES (%s, 'prison', 'County jail', %s, %s, '2026-11-20', %s)",
                      (org, f"SRID=4326;POINT({LON} {LAT})", f"doc-{tag}", f"P-{tag}"))
    sup, worker, auditor = (Caller(client, "W", ("supervisor",)), Caller(client, "W"),
                            Caller(client, "W", ("auditor",)))

    assert client.get("/api/v1/customer-counts", headers=worker.read).status_code == 403
    box = f"{LON - 0.01},{LAT - 0.01},{LON + 0.03},{LAT + 0.01}"
    fc = client.get("/api/v1/customer-counts", headers=auditor.read, params={"bbox": box, "limit": 5000}).json()
    mine = next(f for f in fc["features"] if f["id"] == asset)
    assert mine["geometry"]["type"] == "Point"
    assert mine["properties"] == {"asset_id": asset, "asset_type": "circuit", "name": "Feeder 12", "customers": 1850,
                                  "as_of": "2026-12-01", "source": f"cis-{tag}"}

    def catalogue(c):
        return {x["id"]: x for x in client.get("/api/v1/layers", headers=c.read).json()["layers"]}

    seen = catalogue(sup)
    assert {"assets", "critical_loads", "prisons", "customer_counts", "roadblocks", "flooding"} <= set(seen)
    assert {"source": f"cis-{tag}", "as_of": "2026-12-01", "count": 1} in seen["customer_counts"]["sources"]
    assert {"source": f"doc-{tag}", "as_of": "2026-11-20", "count": 1} in seen["prisons"]["sources"]
    assert seen["prisons"]["href"].endswith("category=prison") and "prison" in seen["critical_loads"]["categories"]
    assert seen["roadblocks"]["href"].endswith("alert_type=roadblock")
    worker_sees = catalogue(worker)
    assert "customer_counts" not in worker_sees and "prisons" in worker_sees
