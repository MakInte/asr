"""Weather pull (Rscribe T7.32; weatherpull.py): the parsers, the versions it writes, the feed, the status and the
configuration API. In an org of its own (org_s), so turning `weather_pull` on touches no other test. The two
services are faked by a dict of URL → answer; the real answers' shapes were read on 2026-12-23 (KS alerts,
KTOP observation, TXZ103 zone, KS storm reports) and are copied into the fixtures below, trimmed."""

from __future__ import annotations

import asyncio
import copy
from datetime import UTC, datetime, timedelta

import pytest

from fieldvoice_api import weatherpull as wp
from fieldvoice_api.db import Database

from .conftest import Caller, set_tenant
from .test_reports import conforms
from .test_scouterstate import org_s  # noqa: F401  (fixture)

T0 = datetime(2026, 12, 23, 18, 0, tzinfo=UTC)
SQUARE = {"type": "Polygon", "coordinates": [[[-97.5, 37.5], [-97.0, 37.5], [-97.0, 38.0], [-97.5, 38.0], [-97.5, 37.5]]]}
ZONE_SQUARE = {"type": "Polygon", "coordinates": [[[-95.2, 39.4], [-94.8, 39.4], [-94.8, 39.8], [-95.2, 39.8],
                                                  [-95.2, 39.4]]]}


def alert(n: str, *, geometry=None, zones=(), severity="Severe", event="Severe Thunderstorm Warning") -> dict:
    return {"id": f"https://api.weather.gov/alerts/urn:oid:2.49.0.1.840.0.{n}", "type": "Feature",
            "geometry": geometry, "properties": {
                "id": f"urn:oid:2.49.0.1.840.0.{n}", "areaDesc": "Atchison; De Kalb", "sent": "2026-12-23T11:53:00-06:00",
                "effective": "2026-12-23T11:53:00-06:00", "onset": "2026-12-23T12:00:00-06:00",
                "expires": "2026-12-23T13:00:00-06:00", "ends": None, "status": "Actual", "messageType": "Alert",
                "severity": severity, "certainty": "Likely", "urgency": "Immediate", "event": event,
                "senderName": "NWS Wichita KS", "headline": f"{event} issued {n}", "description": "x" * 2000,
                "affectedZones": [f"https://api.weather.gov/zones/forecast/{z}" for z in zones],
                "geocode": {"SAME": ["020005"], "UGC": list(zones)}}}


def answers(alerts: list[dict]) -> dict:
    return {
        "https://api.weather.gov/alerts/active?area=KS%2CMO": {"type": "FeatureCollection", "features": alerts,
                                                               "title": "Current watches, warnings, and advisories"},
        "https://api.weather.gov/zones/forecast/KSZ025": {"id": "https://api.weather.gov/zones/forecast/KSZ025",
                                                          "type": "Feature", "geometry": ZONE_SQUARE,
                                                          "properties": {"id": "KSZ025", "name": "Atchison"}},
        "https://api.weather.gov/zones/forecast/KSZ999": None,             # 404
        "https://api.weather.gov/stations/KICT/observations/latest": {
            "type": "Feature", "geometry": {"type": "Point", "coordinates": [-97.43, 37.65]},
            "properties": {"stationId": "KICT", "timestamp": "2026-12-23T17:15:00+00:00", "textDescription": "Cloudy",
                           "temperature": {"unitCode": "wmoUnit:degC", "value": -3, "qualityControl": "V"},
                           "windSpeed": {"unitCode": "wmoUnit:km_h-1", "value": None, "qualityControl": "Z"},
                           "windGust": {"unitCode": "wmoUnit:km_h-1", "value": 53.712, "qualityControl": "V"},
                           "windDirection": {"unitCode": "wmoUnit:degree_(angle)", "value": 340}}},
        "https://api.weather.gov/stations/KXXX/observations/latest": None,
        "https://mesonet.agron.iastate.edu/geojson/lsr.geojson?states=KS%2CMO&hours=24": {
            "type": "FeatureCollection", "features": [
                {"type": "Feature", "geometry": {"type": "Point", "coordinates": [-99.97, 37.76]}, "properties": {
                    "wfo": "DDC", "type": "N", "magf": 58.0, "l": "raw record", "county": "Ford",
                    "typetext": "NON-TSTM WND GST", "state": "KS", "remark": "&&", "city": "3 NW Ft. Dodge",
                    "source": "ASOS/AWOS", "unit": "mph", "valid": "2026-12-23T07:18:00Z", "lon": -99.97, "lat": 37.76,
                    "qualifier": "M", "magnitude": "58"}},
                {"type": "Feature", "geometry": {"type": "Point", "coordinates": [-97.3, 37.7]}, "properties": {
                    "wfo": "ICT", "type": "D", "county": "Sedgwick", "typetext": "TSTM WND DMG", "state": "KS",
                    "remark": "Power lines down on Main St.", "city": "Wichita", "source": "Public", "unit": None,
                    "valid": "2026-12-23T08:02:00Z", "magnitude": ""}}]},
    }


class Fake:
    def __init__(self, table: dict, fail: set[str] = frozenset()):
        self.table, self.fail, self.urls = table, set(fail), []

    def __call__(self, url: str):
        self.urls.append(url)
        if any(url.startswith(f) for f in self.fail):
            raise wp.PullError("api.weather.gov answered 503")
        if url not in self.table:
            raise AssertionError(f"unexpected fetch {url}")
        return copy.deepcopy(self.table[url])


def pull(pg, org_id, fake: Fake, at: datetime) -> dict:
    async def go():
        db = Database(pg["app"])
        await db.open()
        try:
            return await wp.pull_org(db, str(org_id), fake, at)
        finally:
            await db.close()
    return asyncio.run(go())


# ---- parsers ----


def test_alerts_use_their_polygon_or_their_zones_outlines():
    doc = {"features": [alert("1", geometry=SQUARE), alert("2", zones=("KSZ025",)), alert("3", zones=("KSZ025", "KSZ999")),
                        alert("4")]}
    feats, need = wp.alert_features(doc, {})
    assert [f["properties"]["id"] for f in feats] == ["urn:oid:2.49.0.1.840.0.1"]
    assert need == ["https://api.weather.gov/zones/forecast/KSZ025", "https://api.weather.gov/zones/forecast/KSZ999"]
    assert "description" not in feats[0]["properties"] and feats[0]["properties"]["severity"] == "Severe"
    feats, need = wp.alert_features(doc, {"KSZ025": ZONE_SQUARE})
    assert [f["properties"]["id"][-1] for f in feats] == ["1", "2"]                # 3 waits for KSZ999; 4 names nothing
    assert feats[1]["geometry"] == {"type": "MultiPolygon", "coordinates": [ZONE_SQUARE["coordinates"]]}
    assert feats[1]["properties"]["zones"] == "KSZ025"
    assert wp.alert_features(None, {}) == ([], [])
    # A zone URL of another host is never fetched.
    evil = alert("5", zones=())
    evil["properties"]["affectedZones"] = ["https://evil.example/zones/forecast/KSZ025"]
    assert wp.alert_features({"features": [evil]}, {}) == ([], [])


def test_observations_and_storm_reports():
    a = answers([])
    obs = wp.observation_feature("KICT", a["https://api.weather.gov/stations/KICT/observations/latest"])
    assert obs["properties"] == {"station": "KICT", "observed_at": "2026-12-23T17:15:00+00:00", "text": "Cloudy",
                                 "temperature_c": -3.0, "wind_speed_kmh": None, "wind_gust_kmh": 53.71,
                                 "wind_direction_deg": 340.0, "precipitation_3h_mm": None}
    assert wp.observation_feature("KXXX", None) is None
    lsr = wp.lsr_features(a["https://mesonet.agron.iastate.edu/geojson/lsr.geojson?states=KS%2CMO&hours=24"])
    assert [f["properties"]["typetext"] for f in lsr] == ["NON-TSTM WND GST", "TSTM WND DMG"]
    assert "l" not in lsr[0]["properties"] and lsr[0]["properties"]["magnitude"] == "58"
    assert wp.digest(lsr) == wp.digest(lsr[::-1])


# ---- the job ----


def layers_of(superuser, org_id, pull: str) -> list[dict]:
    return [dict(zip(("id", "retired", "n", "who"), r)) for r in superuser.execute(
        "SELECT id, retired_at IS NOT NULL, feature_count, created_by FROM app.weather_layer "
        "WHERE org_id = %s AND pull = %s ORDER BY created_at, id", (org_id, pull)).fetchall()]


def feed_alerts(superuser, org_id) -> list[tuple]:
    return superuser.execute("SELECT headline, severity, body->>'nws_id' FROM app.feed_item WHERE org_id = %s "
                             "AND type = 'weather_alert' ORDER BY seq", (org_id,)).fetchall()


def test_the_pull_writes_versions_announces_new_alerts_and_keeps_the_last_copy(client, pg, superuser, org_s):  # noqa: F811
    org = org_s["id"]
    sup = Caller(client, org="S", roles=("supervisor",))
    worker = Caller(client, org="S")
    r = client.put("/api/v1/weather-pull", headers=sup.read, json={"nws_areas": ["KS", "MO", "KS"],
                                                                   "stations": ["KICT", "KXXX"]})
    assert r.status_code == 200, r.text
    conforms(r.json(), "WeatherPull")
    assert (r.json()["enabled"], r.json()["nws_areas"]) == (False, ["KS", "MO"])
    for bad in ({"nws_areas": ["Kansas"]}, {"stations": ["kict"]}, {"nws_areas": ["KS"] * 21}, {"other": 1}):
        assert client.put("/api/v1/weather-pull", headers=sup.read, json=bad).status_code == 422, bad
    assert client.put("/api/v1/weather-pull", headers=worker.read, json={}).status_code == 403

    table = answers([alert("1", geometry=SQUARE), alert("2", zones=("KSZ025",), severity="Extreme"),
                     alert("3", zones=("KSZ999",))])
    assert pull(pg, org, Fake(table), T0) == {}                                 # the setting is off
    set_tenant(org_s["slug"], pg["migrate"], {"weather_pull": True})

    fake = Fake(table)
    st = pull(pg, org, fake, T0)
    assert st["nws_alerts"] | {} == {"attempt_at": T0.isoformat(), "ok_at": T0.isoformat(), "error": None,
                                     "features": 2, "changed": True, "announced": 2, "zones_fetched": 1,
                                     "left_out": 1}
    assert (st["nws_observations"]["features"], st["iem_lsr"]["features"]) == (1, 2)
    assert all(u.startswith(("https://api.weather.gov/", "https://mesonet.agron.iastate.edu/")) for u in fake.urls)
    assert [x["n"] for x in layers_of(superuser, org, "nws_alerts")] == [2]
    assert layers_of(superuser, org, "nws_alerts")[0]["who"] is None
    assert feed_alerts(superuser, org) == [("Severe Thunderstorm Warning issued 1", "high", "urn:oid:2.49.0.1.840.0.1"),
                                           ("Severe Thunderstorm Warning issued 2", "critical",
                                            "urn:oid:2.49.0.1.840.0.2")]
    assert superuser.execute("SELECT name FROM app.nws_zone WHERE org_id = %s AND id = 'KSZ025'",
                             (org,)).fetchone() == ("Atchison",)

    # The same again: nothing new, and the zone is not fetched again.
    fake = Fake(table)
    st = pull(pg, org, fake, T0 + timedelta(minutes=5))
    assert not any(x["changed"] for x in st.values()) and len(layers_of(superuser, org, "nws_alerts")) == 1
    assert "https://api.weather.gov/zones/forecast/KSZ025" not in fake.urls and len(feed_alerts(superuser, org)) == 2

    # Alert 1 ends, 4 begins: a new version, the old one retired (kept), one feed item.
    table2 = answers([alert("2", zones=("KSZ025",), severity="Extreme"), alert("4", geometry=SQUARE, severity="Minor",
                                                                               event="Wind Advisory")])
    pull(pg, org, Fake(table2), T0 + timedelta(minutes=10))
    versions = layers_of(superuser, org, "nws_alerts")
    assert [(x["retired"], x["n"]) for x in versions] == [(True, 2), (False, 2)]
    assert feed_alerts(superuser, org)[-1] == ("Wind Advisory issued 4", "low", "urn:oid:2.49.0.1.840.0.4")
    old = client.get(f"/api/v1/weather-layers/{versions[0]['id']}", headers=worker.read).json()
    assert len(old["features"]) == 2 and old["layer"]["pull"] == "nws_alerts" and old["layer"]["created_by"] is None

    # NWS down: the alerts layer stays as it was and the status says since when.
    t3 = T0 + timedelta(minutes=15)
    st = pull(pg, org, Fake(table2, fail={"https://api.weather.gov/alerts"}), t3)
    assert st["nws_alerts"]["error"] == "api.weather.gov answered 503"
    assert st["nws_alerts"]["ok_at"] == (T0 + timedelta(minutes=10)).isoformat()
    assert st["nws_alerts"]["attempt_at"] == t3.isoformat() and st["iem_lsr"]["error"] is None
    assert [x["retired"] for x in layers_of(superuser, org, "nws_alerts")] == [True, False]
    view = client.get("/api/v1/weather-pull", headers=worker.read).json()
    conforms(view, "WeatherPull")
    assert view["enabled"] is True and view["status"]["nws_alerts"]["error"] == "api.weather.gov answered 503"
    listed = [x for x in client.get("/api/v1/layers", headers=worker.read).json()["layers"] if x["group"] == "weather"]
    assert {x["kind"] for x in listed} >= {"nws_alert", "observation", "storm_report"}

    # All clear: the current version is retired and none takes its place.
    pull(pg, org, Fake(answers([])), T0 + timedelta(minutes=20))
    assert all(x["retired"] for x in layers_of(superuser, org, "nws_alerts"))
    assert superuser.execute("SELECT count(*) FROM app.audit_event WHERE org_id = %s "
                             "AND action = 'weather.pull_configured'", (org,)).fetchone()[0] == 1


def test_the_job_is_registered_every_five_minutes():
    from fieldvoice_api import jobqueue
    app = jobqueue.make_app("postgresql://unused/x")
    assert "fv:weather_pull" in app.tasks and "fv:weather_pull_all" in app.tasks
    assert any(p.periodic_id == "weather_pull" and p.cron == "*/5 * * * *"
               for p in app.periodic_registry.periodic_tasks.values())


def test_v4_first_orders_ipv4_before_ipv6():
    import socket

    from fieldvoice_api import weatherpull as wp

    v6 = (socket.AF_INET6, socket.SOCK_STREAM, 6, "", ("2001:db8::1", 443, 0, 0))
    v4 = (socket.AF_INET, socket.SOCK_STREAM, 6, "", ("192.0.2.1", 443))
    assert wp.v4_first([v6, v4]) == [v4, v6]
    assert wp.v4_first([v6]) == [v6]
