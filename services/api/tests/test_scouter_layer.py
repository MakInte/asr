"""The scouter position layer (Rscribe plan T7.15): the `scouters` tile layer and `GET /roster?format=geojson`,
on an org of their own (org-s, as test_scouterstate). All synthetic."""

from __future__ import annotations

from .conftest import Caller, set_tenant
from .test_reports import conforms
from .test_scouterstate import PHONE_FIX, Clock, org_s, put, uid_of  # noqa: F401  (fixture)
from .test_tiles import decode, tile_of

Z = 12


def tile(c: Caller, lon=PHONE_FIX["lon"], lat=PHONE_FIX["lat"], z=Z):
    x, y = tile_of(lon, lat, z)
    return c.client.get(f"/api/v1/tiles/scouters/{z}/{x}/{y}.mvt", headers=c.read)


def on_tile(c: Caller, uid: str, **kw) -> dict | None:
    r = tile(c, **kw)
    assert r.status_code == 200, r.text
    return next((f for f in decode(r.content).get("scouters", []) if f["user_id"] == uid), None)


def geojson(c: Caller, **params):
    r = c.client.get("/api/v1/roster", headers=c.read, params={"format": "geojson", **params})
    assert r.status_code == 200, r.text
    assert r.headers["content-type"].startswith("application/geo+json")
    conforms(r.json(), "RosterFeatures")
    return r.json()


def place(superuser, uid: str, ago: str = "0 seconds") -> None:
    """A latest-report place, as T7.11 fills it in from the scouter's newest report."""
    superuser.execute(
        """UPDATE app.scouter_state SET position = ST_SetSRID(ST_MakePoint(%s, %s), 4326)::geography,
                  position_source = 'last_report', last_fix_at = now() - %s::interval WHERE user_id = %s""",
        (PHONE_FIX["lon"], PHONE_FIX["lat"], ago, uid))


def feature(body: dict, uid: str) -> dict | None:
    return next((f for f in body["features"] if f["id"] == uid), None)


def test_only_dispatch_roles_get_the_layer(client, org_s):
    worker = Caller(client, org="S")
    assert tile(worker).status_code == 403
    assert "scouters" not in [x["id"] for x in client.get("/api/v1/tiles", headers=worker.read).json()["layers"]]
    assert client.get("/api/v1/roster", headers=worker.read, params={"format": "geojson"}).status_code == 403
    for role in ("dispatcher", "supervisor", "admin"):
        c = Caller(client, org="S", roles=(role,))
        assert tile(c).status_code == 200, role
        layer = next(x for x in client.get("/api/v1/tiles", headers=c.read).json()["layers"] if x["id"] == "scouters")
        assert layer["minzoom"] == 0 and set(layer["fields"]) == {
            "user_id", "display_name", "state", "stale", "position_source", "fix_at", "age_s"}
    auditor = Caller(client, org="S", roles=("auditor",))
    assert tile(auditor).status_code == 403
    r = client.get("/api/v1/roster", headers=Caller(client, org="S", roles=("dispatcher",)).read,
                   params={"format": "kml"})
    assert r.status_code in (400, 422)


def test_a_live_fix_is_drawn_only_while_live_positions_is_on(client, org_s, pg, superuser):
    disp = Caller(client, org="S", roles=("dispatcher",))
    c = Caller(client, org="S")
    device = c.enrol()
    uid, at = uid_of(superuser, device), Clock()
    set_tenant(org_s["slug"], pg["migrate"], {"live_positions": True})
    try:
        assert put(c, device, "available", at(), position=PHONE_FIX).json()["position_source"] == "live"
        f = on_tile(disp, uid)
        assert f and (f["state"], f["position_source"], f["stale"], f["display_name"]) == (
            "available", "live", False, c.sub)
        assert 0 <= f["age_s"] < 120 and f["fix_at"]
        g = feature(geojson(disp), uid)
        assert g["geometry"] == {"type": "Point", "coordinates": [PHONE_FIX["lon"], PHONE_FIX["lat"]]}
        assert g["properties"]["position_source"] == "live" and 0 <= g["properties"]["age_s"] < 120
        assert "position" not in g["properties"] and g["properties"]["battery"] is None
        # Below every zoom: the layer's minzoom is 0, so the world tile has them too.
        assert on_tile(disp, uid, z=0)
        # A tile elsewhere does not.
        assert on_tile(disp, uid, lon=-96.8, lat=32.78) is None
    finally:
        set_tenant(org_s["slug"], pg["migrate"], {"live_positions": False})
    # The stored live fix is still in the table, but neither view draws it now (they have no report place).
    assert superuser.execute("SELECT position_source FROM app.scouter_state WHERE user_id = %s",
                             (uid,)).fetchone()[0] == "live"
    assert on_tile(disp, uid) is None
    body = geojson(disp)
    assert feature(body, uid) is None and body["live_positions"] is False


def test_the_last_report_place_carries_its_age(client, org_s, superuser):
    disp = Caller(client, org="S", roles=("supervisor",))
    c = Caller(client, org="S")
    device = c.enrol()
    uid, at = uid_of(superuser, device), Clock()
    assert put(c, device, "en_route", at()).status_code == 200
    assert on_tile(disp, uid) is None and feature(geojson(disp), uid) is None   # no place yet
    place(superuser, uid, "25 minutes")
    f = on_tile(disp, uid)
    assert f["position_source"] == "last_report" and f["state"] == "en_route"
    assert 25 * 60 - 5 <= f["age_s"] <= 25 * 60 + 120
    g = feature(geojson(disp), uid)
    assert g["properties"]["position_source"] == "last_report"
    assert abs(g["properties"]["age_s"] - f["age_s"]) < 120
    # A scouter going stale still shows, flagged.
    superuser.execute("UPDATE app.scouter_state SET heartbeat_at = now() - interval '6 minutes' WHERE user_id = %s",
                      (uid,))
    assert on_tile(disp, uid)["stale"] is True
    assert feature(geojson(disp), uid)["properties"]["stale"] is True


def test_off_shift_scouters_leave_the_map_but_stay_in_the_geojson(client, org_s, superuser):
    disp = Caller(client, org="S", roles=("dispatcher",))
    c = Caller(client, org="S")
    device = c.enrol()
    uid, at = uid_of(superuser, device), Clock()
    assert put(c, device, "available", at()).status_code == 200
    place(superuser, uid)
    assert on_tile(disp, uid)
    assert put(c, device, "off_shift", at()).status_code == 200
    place(superuser, uid)   # each report sets the place again (none here: no report); put one back
    assert on_tile(disp, uid) is None
    # The GeoJSON follows the roster's filters: off-shift scouters are in it unless off_shift=false.
    assert feature(geojson(disp), uid)["properties"]["state"] == "off_shift"
    assert feature(geojson(disp, off_shift="false"), uid) is None
