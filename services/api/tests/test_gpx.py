"""GPX export (Rscribe T7.34): the writer, one report for a GPS, device trails and the reports layer.

The golden GPX files for faults and assets are in test_exports (fixtures/exports/*.gpx). Both, and the files
these tests make, were checked once by hand against topografix's GPX 1.1 XSD (no validator ships with the
api); the structural checks here hold the parts a GPS cares about.
"""

from __future__ import annotations

import csv
import io
from datetime import UTC, datetime, timedelta
from xml.etree import ElementTree

import pytest

from fieldvoice_api.geoformats import Field, Track, TrackPoint, segment_breaks, write_gpx

from .conftest import Caller, photo_put
from .test_feed import me
from .test_reportview import report

GPX = "{http://www.topografix.com/GPX/1/1}"
RS = "{https://rscribe.invalid/gpx/1}"
T0 = datetime(2026, 9, 14, 13, 0, tzinfo=UTC)


def parse(data: bytes) -> ElementTree.Element:
    doc = ElementTree.fromstring(data)
    assert doc.tag == f"{GPX}gpx" and doc.get("version") == "1.1"
    # GPX 1.1 order: metadata, every wpt, then rte, then trk
    kinds = [c.tag.removeprefix(GPX) for c in doc]
    assert kinds == sorted(kinds, key=["metadata", "wpt", "rte", "trk", "extensions"].index), kinds
    return doc


def test_the_writer_makes_waypoints_tracks_and_closed_rings():
    fields = [Field("id", "string"), Field("kind", "string"), Field("n", "integer"), Field("ok", "boolean")]
    ring = [[-97.0, 35.0], [-96.99, 35.0], [-96.99, 35.01], [-97.0, 35.0]]
    feats = [
        {"id": "a", "kind": "pole & <tap>", "n": 3, "ok": True, "created_at": "2026-09-14T13:05:00Z",
         "geometry": {"type": "Point", "coordinates": [-97.123456789, 35.5]}},
        {"id": "b", "kind": None, "geometry": {"type": "MultiPoint", "coordinates": [[-97, 35], [-97.1, 35.1]]}},
        {"id": "c", "geometry": {"type": "MultiLineString", "coordinates": [[[-97, 35], [-97.1, 35]], [[-98, 36], [-98, 36.1]]]}},
        {"id": "d", "geometry": {"type": "Polygon", "coordinates": [ring]}},
        {"id": "e", "geometry": None},
    ]
    out, skipped = write_gpx("Test & co", fields, feats, "about", time_field="created_at")
    assert skipped == 1
    doc = parse(out)
    assert doc.find(f"{GPX}metadata/{GPX}name").text == "Test & co"
    wpts = doc.findall(f"{GPX}wpt")
    assert [(w.find(f"{GPX}name").text, w.get("lat"), w.get("lon")) for w in wpts] == [
        ("a", "35.5", "-97.1234568"), ("b", "35", "-97"), ("b", "35.1", "-97.1")]
    assert wpts[0].find(f"{GPX}time").text == "2026-09-14T13:05:00Z" and wpts[1].find(f"{GPX}time") is None
    assert wpts[0].find(f"{GPX}desc").text == "id: a\nkind: pole & <tap>\nn: 3\nok: true"
    assert {f.get("name"): f.text for f in wpts[0].findall(f"{GPX}extensions/{RS}field")} == {
        "id": "a", "kind": "pole & <tap>", "n": "3", "ok": "true"}
    trks = doc.findall(f"{GPX}trk")
    assert [t.find(f"{GPX}name").text for t in trks] == ["c", "d"]
    assert len(trks[0].findall(f"{GPX}trkseg")) == 2 and trks[0].find(f"{GPX}type") is None
    assert trks[1].find(f"{GPX}type").text == "polygon"
    pts = trks[1].findall(f"{GPX}trkseg/{GPX}trkpt")
    assert len(pts) == 4 and (pts[0].get("lat"), pts[0].get("lon")) == (pts[-1].get("lat"), pts[-1].get("lon"))

    with pytest.raises(ValueError):
        write_gpx("x", [], [{"id": "z", "geometry": {"type": "Point", "coordinates": [35.0, -97.0]}}])


def test_tracks_break_at_a_gap_or_a_restart():
    times = [(T0, 1), (T0 + timedelta(seconds=10), 1), (T0 + timedelta(seconds=20), 2),
             (T0 + timedelta(minutes=10), 2), (T0 + timedelta(minutes=11), 2)]
    breaks = segment_breaks(times)
    assert breaks == {2, 3}
    track = Track("Pat (0123abcd)", [TrackPoint(-97 + i / 100, 35, t, 300.04 if i == 0 else None)
                                     for i, (t, _) in enumerate(times)], "five fixes", breaks)
    doc = parse(write_gpx("Trails", [], [], "", [track])[0])
    [trk] = doc.findall(f"{GPX}trk")
    segs = trk.findall(f"{GPX}trkseg")
    assert [len(s) for s in segs] == [2, 1, 2]
    first = segs[0][0]
    assert first.find(f"{GPX}ele").text == "300.0" and first.find(f"{GPX}time").text == "2026-09-14T13:00:00Z"
    assert trk.find(f"{GPX}desc").text == "five fixes"


@pytest.fixture
def sworker(stub_client):
    return Caller(stub_client)


@pytest.fixture
def boss(stub_client):
    return Caller(stub_client, roles=("supervisor",))


def _pin(superuser, rid: str, lon: float, lat: float) -> None:
    """report.geom is generated from the body's location"""
    superuser.execute("UPDATE app.report SET body = jsonb_set(body, '{location}', %s::jsonb) WHERE id = %s",
                      (f'{{"verdict": "pin", "point": {{"type": "Point", "coordinates": [{lon}, {lat}]}}}}', rid))


def _trail(superuser, sid: str, fixes: list[tuple[int, int, float, float]]) -> None:
    """(boot, seconds after the session opened, lon, lat) for the session's device."""
    for i, (boot, sec, lon, lat) in enumerate(fixes):
        superuser.execute(
            """INSERT INTO app.device_trail (org_id, device_id, boot, t_mono_ns, t_utc, geom, accuracy_m, alt_m,
                                             tier, payload)
               SELECT s.org_id, s.device_id, %s, %s, s.t0_utc + %s * interval '1 second',
                      ST_SetSRID(ST_MakePoint(%s, %s), 4326)::geography, 5, 310, 'fine', '{}'::jsonb
               FROM app.session s WHERE s.id = %s""", (boot, (i + 1) * 1_000_000_000, sec, lon, lat, sid))


def test_a_report_as_gpx_has_its_pin_photos_and_track(sworker, boss, stub_client, superuser):
    sid, rep, device = report(sworker)
    rid = rep["id"]
    _pin(superuser, rid, -105.003, 40.003)
    taken = photo_put(sworker, device, session_id=sid, kind="during", where=(-105.01, 40.01))
    assert taken.status_code == 201, taken.text
    # two fixes before the session (boot 1), then one after a restart (boot 2), then one 7 minutes later
    _trail(superuser, sid, [(1, -120, -105.0, 40.0), (1, -60, -105.001, 40.001), (2, 5, -105.002, 40.002),
                            (2, 425, -105.003, 40.003)])

    r = boss.client.get(f"/api/v1/reports/{rid}/gpx", headers=boss.read)
    assert r.status_code == 200, r.text
    assert r.headers["content-type"] == "application/gpx+xml"
    assert r.headers["content-disposition"] == f'attachment; filename="rscribe-{rid}.gpx"'
    doc = parse(r.content)
    wpts = doc.findall(f"{GPX}wpt")
    assert [w.find(f"{GPX}name").text for w in wpts] == [rid, taken.json()["id"]]
    assert (wpts[0].get("lon"), wpts[0].get("lat")) == ("-105.003", "40.003")
    pin = {f.get("name"): f.text for f in wpts[0].findall(f"{GPX}extensions/{RS}field")}
    assert pin["type"] == rep["type"] and pin["severity"] == rep["severity"] and "photo_of" not in pin
    photo = {f.get("name"): f.text for f in wpts[1].findall(f"{GPX}extensions/{RS}field")}
    assert photo == {"photo_of": rid, "acc_m": "5.0"}
    [trk] = doc.findall(f"{GPX}trk")
    assert [len(s) for s in trk.findall(f"{GPX}trkseg")] == [2, 1, 1]   # a restart, then a 7-minute gap
    assert trk.find(f"{GPX}trkseg/{GPX}trkpt/{GPX}ele").text == "310.0"

    # The author may have it; another field worker never sees the report at all
    assert sworker.client.get(f"/api/v1/reports/{rid}/gpx", headers=sworker.read).status_code == 200
    other = Caller(stub_client)
    assert other.client.get(f"/api/v1/reports/{rid}/gpx", headers=other.read).status_code == 404
    audited = superuser.execute("SELECT detail FROM app.audit_event WHERE action = 'report.gpx' AND subject = %s "
                                "ORDER BY seq", (rid,)).fetchall()
    assert [a[0] for a in audited] == [{"photos": 1, "trail_points": 4}] * 2


def test_trails_export_for_oversight_only_within_a_window(sworker, boss, stub_client, superuser):
    sid, rep, device = report(sworker)
    _trail(superuser, sid, [(1, 0, -104.5, 39.5), (1, 30, -104.501, 39.5), (1, 900, -104.502, 39.5)])
    t0 = superuser.execute("SELECT t0_utc FROM app.session WHERE id = %s", (sid,)).fetchone()[0]
    window = {"from": (t0 - timedelta(minutes=1)).isoformat(), "to": (t0 + timedelta(hours=1)).isoformat(),
              "device_id": device}

    def get(c, fmt, **q):
        return c.client.get("/api/v1/exports/trails", headers=c.read, params={**window, "format": fmt, **q})

    r = get(boss, "gpx")
    assert r.status_code == 200, r.text
    assert r.headers["content-type"] == "application/gpx+xml" and r.headers["x-export-rows"] == "3"
    [trk] = parse(r.content).findall(f"{GPX}trk")
    assert trk.find(f"{GPX}name").text.endswith(f"({device[:8]})")
    assert [len(s) for s in trk.findall(f"{GPX}trkseg")] == [2, 1]      # 14.5 minutes apart
    rows = list(csv.DictReader(io.StringIO(get(boss, "csv").text)))
    assert [(x["lon"], x["lat"]) for x in rows] == [("-104.5", "39.5"), ("-104.501", "39.5"), ("-104.502", "39.5")]
    assert rows[0]["device_id"] == device and rows[0]["user"] and rows[0]["alt_m"] == "310.0"
    assert get(boss, "geojson").json()["features"][0]["geometry"]["coordinates"] == [-104.5, 39.5]
    assert get(boss, "csv", bbox="-104.5005,39.4,-104.4,39.6").headers["x-export-rows"] == "1"
    assert get(boss, "shapefile").status_code == 200 and get(boss, "kml").status_code == 200

    # Refused: field workers, a window too long or backwards, a user limited to some territories
    assert get(sworker, "gpx").status_code == 403
    long = {"from": (t0 - timedelta(days=8)).isoformat(), "to": t0.isoformat()}
    assert get(boss, "gpx", **long).status_code == 400
    assert get(boss, "gpx", **{"from": t0.isoformat(), "to": t0.isoformat()}).status_code == 400
    assert boss.client.get("/api/v1/exports/trails", headers=boss.read, params={"format": "gpx"}).status_code == 400
    limited = Caller(stub_client, roles=("supervisor",))
    org = superuser.execute("SELECT org_id FROM app.session WHERE id = %s", (sid,)).fetchone()[0]
    ter = superuser.execute("INSERT INTO app.territory (org_id, name, geom) VALUES (%s, 'T gpx', ST_Multi("
                            "ST_MakeEnvelope(-105, 39, -104, 40, 4326))::geography) RETURNING id", (org,)).fetchone()[0]
    superuser.execute("INSERT INTO app.user_access (org_id, user_id, work_functions, territory_ids) "
                      "VALUES (%s, %s, '{}', %s)", (org, me(limited)["id"], [ter]))
    assert get(limited, "gpx").status_code == 403

    audited = superuser.execute(
        "SELECT detail FROM app.audit_event WHERE action = 'export.download' AND subject = 'trails' "
        "AND detail ->> 'device_id' = %s ORDER BY seq", (device,)).fetchall()
    assert audited[0][0]["format"] == "gpx" and audited[0][0]["rows"] == 3 and audited[0][0]["devices"] == 1


def test_reports_are_an_export_layer_in_every_format(sworker, boss, superuser):
    sid, rep, device = report(sworker)
    rid = rep["id"]
    _pin(superuser, rid, -103.25, 38.75)
    bbox = "-103.26,38.74,-103.24,38.76"

    def get(c, fmt):
        return c.client.get("/api/v1/exports/reports", headers=c.read, params={"format": fmt, "bbox": bbox})

    r = get(boss, "gpx")
    assert r.status_code == 200, r.text
    [w] = parse(r.content).findall(f"{GPX}wpt")
    assert w.find(f"{GPX}name").text == rid and w.find(f"{GPX}time") is not None
    fields = {f.get("name"): f.text for f in w.findall(f"{GPX}extensions/{RS}field")}
    assert fields["review_state"] == rep["review_state"] and fields["author"]
    rows = list(csv.DictReader(io.StringIO(get(sworker, "csv").text)))
    assert [x["id"] for x in rows] == [rid] and "author" not in rows[0]      # names need user.read
    superuser.execute("UPDATE app.report SET review_state = 'withdrawn' WHERE id = %s", (rid,))
    assert get(boss, "csv").headers["x-export-rows"] == "0"
