"""GIS keys and the read-only OGC API Features endpoints (plan 5.2). All data synthetic."""

from __future__ import annotations

import base64
import random
import uuid

import pytest

from .conftest import Caller
from .test_operations import org_w  # noqa: F401 - fixture

OGC = "/api/v1/ogc"


def basic(key: str, user: str = "arcgis") -> dict[str, str]:
    return {"Authorization": "Basic " + base64.b64encode(f"{user}:{key}".encode()).decode()}


def make_key(client, caller, name="ArcGIS Pro", **body):
    r = client.post("/api/v1/gis-keys", headers=caller.read, json={"name": name, **body})
    assert r.status_code == 201, r.text
    return r.json()


@pytest.fixture
def people(client, org_w):
    boss, worker, admin = (Caller(client, org="W", roles=("supervisor",)), Caller(client, org="W"),
                           Caller(client, org="W", roles=("admin",)))
    for c in (boss, worker, admin):
        assert client.get("/api/v1/config", headers=c.read).status_code == 200
    return boss, worker, admin


def test_gis_keys_are_made_once_listed_and_revoked(client, people, superuser):
    boss, worker, admin = people
    made = make_key(client, boss, expires_in_days=30)
    key = made["key"]
    assert key.startswith("fvk_") and made["prefix"] == key[:len(made["prefix"])] and len(made["prefix"]) < len(key)
    stored = superuser.execute("SELECT key_hash, prefix, expires_at - created_at FROM app.gis_key WHERE id = %s",
                               (made["id"],)).fetchone()
    assert len(stored[0]) == 32 and key.encode() not in stored[0] and stored[2].days == 30
    assert superuser.execute("SELECT count(*) FROM app.gis_key WHERE prefix = %s", (key,)).fetchone()[0] == 0

    listed = client.get("/api/v1/gis-keys", headers=boss.read).json()["keys"]
    assert [k["id"] for k in listed] == [made["id"]] and "key" not in listed[0]
    assert made["id"] in [k["id"] for k in client.get("/api/v1/gis-keys", headers=admin.read).json()["keys"]]
    other = make_key(client, admin, "Enterprise")
    assert other["id"] not in [k["id"] for k in client.get("/api/v1/gis-keys", headers=boss.read).json()["keys"]]

    # A field worker can't make one; a supervisor can't revoke an admin's
    assert client.post("/api/v1/gis-keys", headers=worker.read, json={"name": "x"}).status_code == 403
    assert client.delete(f"/api/v1/gis-keys/{other['id']}", headers=boss.read).status_code == 404
    assert client.post("/api/v1/gis-keys", headers=boss.read, json={"name": "x", "expires_in_days": 400}
                       ).status_code == 422
    assert client.post("/api/v1/gis-keys", headers=boss.read, json={"name": ""}).status_code == 422

    # Revoked by its owner (again is a no-op), and by an admin
    assert client.delete(f"/api/v1/gis-keys/{made['id']}", headers=boss.read).status_code == 204
    assert client.delete(f"/api/v1/gis-keys/{made['id']}", headers=boss.read).status_code == 204
    third = make_key(client, boss, "Third")
    assert client.delete(f"/api/v1/gis-keys/{third['id']}", headers=admin.read).status_code == 204
    rows = superuser.execute("SELECT action, subject FROM app.audit_event WHERE subject IN (%s, %s) ORDER BY seq",
                             (made["id"], third["id"])).fetchall()
    assert rows == [("gis_key.created", made["id"]), ("gis_key.revoked", made["id"]),
                    ("gis_key.created", third["id"]), ("gis_key.revoked", third["id"])]

    # At most 10 live keys each (both of the boss's so far are revoked)
    for i in range(10):
        make_key(client, boss, f"k{i}")
    r = client.post("/api/v1/gis-keys", headers=boss.read, json={"name": "eleventh"})
    assert (r.status_code, r.json()["code"]) == (409, "too_many_keys")


def test_a_gis_key_reads_ogc_layers_and_nothing_else(client, people, superuser, org_w):
    boss, worker, _ = people
    org = str(org_w)
    lon, lat, tag = round(random.uniform(-110, -85), 4), round(random.uniform(33, 44), 4), uuid.uuid4().hex[:8]
    bbox = f"{lon},{lat},{lon + 0.01},{lat + 0.01}"
    filed = []
    for dx in (0.002, 0.004, 0.006):
        r = client.post("/api/v1/hazard-flags", headers=worker.read, json={
            "hazard_type": "tree_on_line", "severity": "high", "confirm_new": True,
            "point": {"type": "Point", "coordinates": [lon + dx, lat + 0.005]}})
        assert r.status_code == 201, r.text
        filed.append(r.json()["id"])
    drill = client.post("/api/v1/storm-events", headers=boss.read,
                        json={"name": f"Drill {tag}", "exercise": True}).json()["id"]
    superuser.execute("UPDATE app.hazard_flag SET storm_event_id = %s WHERE org_id = %s AND id = %s",
                      (drill, org, filed[2]))
    key = make_key(client, boss)
    gis = basic(key["key"])

    # No credentials: both challenges, so ArcGIS asks for a user name and password
    r = client.get(OGC)
    assert r.status_code == 401 and r.headers["www-authenticate"].startswith('Basic realm="Rscribe GIS"')

    landing = client.get(OGC, headers=gis)
    assert landing.status_code == 200, landing.text
    rels = {lk["rel"]: lk["href"] for lk in landing.json()["links"]}
    assert rels["conformance"] == "http://testserver/api/v1/ogc/conformance"
    conf = client.get(rels["conformance"], headers=gis).json()["conformsTo"]
    assert "http://www.opengis.net/spec/ogcapi-features-1/1.0/conf/geojson" in conf
    cols = client.get(rels["data"], headers=gis).json()["collections"]
    assert [c["id"] for c in cols] == ["faults", "assets", "critical_loads", "patrol_zones", "reports"]
    faults = next(c for c in cols if c["id"] == "faults")
    assert faults["extent"]["spatial"]["crs"].endswith("CRS84") and "temporal" in faults["extent"]
    assert "temporal" not in next(c for c in cols if c["id"] == "assets")["extent"]

    # Items: paged with absolute next links, the drill left out, names shown to a supervisor's key only
    items = next(lk["href"] for lk in faults["links"] if lk["rel"] == "items")
    first = client.get(items, headers=gis, params={"bbox": bbox, "limit": 1})
    assert first.status_code == 200 and first.headers["content-type"] == "application/geo+json"
    page = first.json()
    assert (page["numberMatched"], page["numberReturned"]) == (2, 1)
    assert [f["id"] for f in page["features"]] == [min(filed[:2])]
    assert page["features"][0]["properties"]["identified_by"] == worker.sub
    nxt = next(lk["href"] for lk in page["links"] if lk["rel"] == "next")
    assert nxt.startswith("http://testserver/api/v1/ogc/collections/faults/items?") and "offset=1" in nxt
    second = client.get(nxt, headers=gis).json()
    assert [f["id"] for f in second["features"]] == [max(filed[:2])]
    assert "next" not in {lk["rel"] for lk in second["links"]}
    as_worker = client.get(items, headers=worker.read, params={"bbox": bbox}).json()
    assert as_worker["numberMatched"] == 2 and "identified_by" not in as_worker["features"][0]["properties"]
    drilled = client.get(items, headers=gis, params={"bbox": bbox, "storm_event_id": drill}).json()
    assert [f["id"] for f in drilled["features"]] == [filed[2]]

    # datetime: inclusive intervals; ignored for a layer with no time
    def matched(**params):
        r = client.get(items, headers=gis, params={"bbox": bbox, **params})
        assert r.status_code == 200, r.text
        return r.json()["numberMatched"]
    assert matched(datetime="../2100-01-01T00:00:00Z") == 2
    assert matched(datetime="2100-01-01T00:00:00Z/..") == 0
    assert client.get(f"{OGC}/collections/assets/items", headers=gis,
                      params={"datetime": "2100-01-01T00:00:00Z/.."}).status_code == 200
    for bad in ("yesterday", "2026-01-01T00:00:00", "../..", "2026-02-01T00:00:00Z/2026-01-01T00:00:00Z"):
        assert client.get(items, headers=gis, params={"datetime": bad}).status_code == 400, bad

    # One feature; a drill's only with its storm named
    one = client.get(f"{items}/{filed[0]}", headers=gis)
    assert one.status_code == 200 and one.json()["id"] == filed[0] and one.json()["geometry"]["type"] == "Point"
    assert client.get(f"{items}/{filed[2]}", headers=gis).status_code == 404
    assert client.get(f"{OGC}/collections/users", headers=gis).status_code == 404
    assert client.get(items, headers=gis, params={"f": "xml"}).status_code == 400

    # Bearer works too, and the key as the user name; the key works on OGC routes only
    assert client.get(OGC, headers={"Authorization": f"Bearer {key['key']}"}).status_code == 200
    assert client.get(OGC, headers={"Authorization": "Basic " + base64.b64encode(
        f"{key['key']}:".encode()).decode()}).status_code == 200
    assert client.get("/api/v1/hazard-flags", headers=gis).status_code == 401
    assert client.get("/api/v1/gis-keys", headers={"Authorization": f"Bearer {key['key']}"}).status_code == 401

    # A DPoP-only org still takes the key: desktop GIS can't sign proofs
    superuser.execute("UPDATE app.org SET settings = settings || '{\"dpop_required\": true}' WHERE id = %s", (org,))
    try:
        assert client.get(OGC, headers=worker.read).status_code == 401
        assert client.get(OGC, headers=gis).status_code == 200
    finally:
        superuser.execute("UPDATE app.org SET settings = settings || '{\"dpop_required\": false}' WHERE id = %s",
                          (org,))

    # Audited, with the key; a key's use once an hour, not per request
    detail = superuser.execute("SELECT detail FROM app.audit_event WHERE org_id = %s AND action = 'export.ogc' "
                               "ORDER BY seq DESC LIMIT 1", (org,)).fetchone()[0]
    assert detail["credential"] == "gis_key" and detail["gis_key_id"] == key["id"]
    assert superuser.execute("SELECT count(*) FROM app.audit_event WHERE action = 'gis_key.used' AND subject = %s",
                             (key["id"],)).fetchone()[0] == 1
    assert superuser.execute("SELECT last_used_at IS NOT NULL FROM app.gis_key WHERE id = %s",
                             (key["id"],)).fetchone()[0]


def test_a_gis_key_stops_when_it_or_its_user_does(client, people, superuser, org_w):
    boss, _, _ = people
    org = str(org_w)

    def status(k: str) -> int:
        return client.get(OGC, headers=basic(k)).status_code

    expired = make_key(client, boss, "old")
    superuser.execute("UPDATE app.gis_key SET created_at = now() - interval '2 days', expires_at = now() - "
                      "interval '1 day' WHERE id = %s", (expired["id"],))
    assert status(expired["key"]) == 401
    revoked = make_key(client, boss, "revoked")
    assert status(revoked["key"]) == 200
    client.delete(f"/api/v1/gis-keys/{revoked['id']}", headers=boss.read)
    r = client.get(OGC, headers=basic(revoked["key"]))
    assert r.status_code == 401 and "revoked" in r.json()["detail"] and "Basic" in r.headers["www-authenticate"]
    # Unknown, forged for another org, malformed
    live = make_key(client, boss, "live")["key"]
    assert status(live[:-4] + "AAAA") == 401
    assert status("fvk_" + uuid.uuid4().hex + live[36:]) == 401
    assert status("fvk_nothex_x") == 401
    assert client.get(OGC, headers={"Authorization": "Basic !!!"}).status_code == 401
    assert client.get(OGC, headers=basic("not-a-key")).status_code == 401
    # Its user disabled
    superuser.execute("UPDATE app.app_user SET status = 'disabled' WHERE org_id = %s AND kc_sub = %s", (org, boss.sub))
    try:
        assert status(live) == 403
    finally:
        superuser.execute("UPDATE app.app_user SET status = 'active' WHERE org_id = %s AND kc_sub = %s",
                          (org, boss.sub))
    assert status(live) == 200
