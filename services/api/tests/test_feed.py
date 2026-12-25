"""The live feed (Rscribe plan T7.14; feed.py, migration 0041): items written with the changes they mirror,
read with paging and filters, saved filters, who sees what, the stream's feed mode, and retention.

Most of it runs on an org of its own (org-s, new each run, as test_scouterstate), so the feed starts empty.
The pipeline's items run in org P with the pipeline's fixtures. All synthetic.
"""

from __future__ import annotations

import uuid
from datetime import UTC, datetime, timedelta

import psycopg
import pytest

from fieldvoice_api import retention

from .conftest import Caller, set_tenant
from .test_events import Sse, server  # noqa: F401  (fixture)
from .test_layers import layer_body
from .test_pipeline import org_p, pclient  # noqa: F401  (fixtures)
from .test_reports import conforms
from .test_scouterstate import PHONE_FIX, Clock, org_s, put, uid_of  # noqa: F401  (fixture)
from .test_verification import HEARD, extract, submit, transcribed

LON, LAT = -88.2, 40.1


def fault(c: Caller, lon: float = LON, lat: float = LAT, severity: str = "high", hazard: str = "wire_down") -> dict:
    r = c.client.post("/api/v1/hazard-flags", headers=c.read,
                      json={"hazard_type": hazard, "severity": severity, "confirm_new": True,
                            "point": {"type": "Point", "coordinates": [lon, lat]}})
    assert r.status_code == 201, r.text
    return r.json()


def feed(c: Caller, **params) -> dict:
    r = c.client.get("/api/v1/feed", headers=c.read, params=params)
    assert r.status_code == 200, r.text
    conforms(r.json(), "FeedPage")
    return r.json()


def me(c: Caller) -> dict:
    r = c.client.get("/api/v1/me", headers=c.read)
    assert r.status_code == 200, r.text
    return r.json()["user"]


def err(r) -> tuple[int, str]:
    return r.status_code, r.json().get("code")


def ours(page: dict, *uids: str) -> list[dict]:
    """The items about these users (the module's tests share org-s)."""
    return [i for i in page["items"] if i["user_id"] in uids]


# ---- writing and reading ---------------------------------------------------------------------------------


def test_faults_make_items_listed_newest_first_and_paged_both_ways(client, org_s, superuser):
    worker, desk = Caller(client, "S"), Caller(client, "S", ("dispatcher",))
    w = me(worker)
    a = fault(worker, severity="low", hazard="tree_on_line")
    b = fault(worker, lon=LON + 0.01)
    page = feed(desk, user=w["id"])
    assert [(i["type"], i["refs"]["flag_id"]) for i in page["items"]] == [("fault_filed", b["id"]),
                                                                          ("fault_filed", a["id"])]
    first = page["items"][1]
    assert first["headline"] == f"{w['display_name']} reported a tree on line fault"
    assert (first["severity"], first["user_name"], first["audio_session_id"]) == ("low", w["display_name"], None)
    assert first["geometry"] == {"type": "Point", "coordinates": [LON, LAT]}
    assert first["links"] == {"flag": f"/api/v1/hazard-flags/{a['id']}"}
    assert page["items"][0]["seq"] > first["seq"] and page["head"] >= page["items"][0]["seq"]
    assert superuser.execute("SELECT count(*) FROM app.event WHERE org_id = %s AND seq = %s AND type = 'feed' "
                             "AND audience = 'dashboard'", (org_s["id"], first["seq"])).fetchone()[0] == 1

    one = feed(desk, user=w["id"], limit=1)
    assert [i["seq"] for i in one["items"]] == [page["items"][0]["seq"]] and one["next"] == {"before": one["items"][0]["seq"]}
    rest = feed(desk, user=w["id"], limit=1, before=one["next"]["before"])
    assert [i["seq"] for i in rest["items"]] == [first["seq"]] and rest["next"] is None
    up = feed(desk, user=w["id"], after=first["seq"] - 1, limit=1)    # catching up: oldest first
    assert [i["seq"] for i in up["items"]] == [first["seq"]] and up["next"] == {"after": first["seq"]}
    assert err(desk.client.get("/api/v1/feed", headers=desk.read, params={"after": 1, "before": 2})) == (
        400, "invalid_request")


def test_a_fault_moving_through_its_states_is_one_item_a_move(client, org_s):
    worker, boss = Caller(client, "S"), Caller(client, "S", ("supervisor",))
    f = fault(worker, lon=LON + 0.02)
    r = client.post(f"/api/v1/hazard-flags/{f['id']}/transitions", headers={**boss.read, "If-Match": f'"{f["version"]}"'},
                    json={"to": "cancelled", "note": "a branch, not a wire"})
    assert r.status_code == 200, r.text
    b = me(boss)
    item = ours(feed(boss, types="fault_changed"), b["id"])[0]
    assert item["headline"] == f"{b['display_name']}: wire down fault moved to cancelled"
    assert item["body"]["from_status"] == "reported" and item["body"]["status"] == "cancelled"


def test_the_query_filters(client, org_s):
    worker, other, desk = Caller(client, "S"), Caller(client, "S"), Caller(client, "S", ("dispatcher",))
    w, o = me(worker), me(other)
    fault(worker, lon=LON + 0.1, severity="low", hazard="pole_leaning")
    fault(worker, lon=LON + 0.1, severity="critical", hazard="fire")
    fault(other, lon=LON + 0.5, severity="medium", hazard="pole_leaning")
    both = lambda **p: [(i["user_id"], i["body"]["hazard_type"]) for i in ours(feed(desk, **p), w["id"], o["id"])]  # noqa: E731
    assert both(severity="medium") == [(o["id"], "pole_leaning"), (w["id"], "fire")]
    assert both(bbox=f"{LON + 0.05},{LAT - 0.1},{LON + 0.2},{LAT + 0.1}") == [(w["id"], "fire"), (w["id"], "pole_leaning")]
    assert both(q="POLE LEANING") == [(o["id"], "pole_leaning"), (w["id"], "pole_leaning")]
    assert both(types="fault_changed,break_glass") == []
    assert both(user=o["id"]) == [(o["id"], "pole_leaning")]
    assert both(q="100%_") == []                                   # LIKE's wildcards are plain text
    for bad in ({"types": "fault_filed,nope"}, {"bbox": "1,2,3"}, {"bbox": "10,0,5,1"}, {"bbox": "a,b,c,d"}):
        assert desk.client.get("/api/v1/feed", headers=desk.read, params=bad).status_code == 400, bad
    assert desk.client.get("/api/v1/feed", headers=desk.read, params={"severity": "huge"}).status_code == 400


# ---- saved filters ---------------------------------------------------------------------------------------


def test_saved_filters_are_ones_own_and_apply(client, org_s):
    worker, desk, peer = Caller(client, "S"), Caller(client, "S", ("dispatcher",)), Caller(client, "S", ("dispatcher",))
    w = me(worker)
    fault(worker, lon=LON + 1, severity="critical", hazard="fire")
    fault(worker, lon=LON + 1, severity="low")
    body = {"name": "Big ones", "rule": {"types": ["fault_filed"], "min_severity": "high", "user_ids": [w["id"]]}}
    r = client.post("/api/v1/feed-filters", headers=desk.read, json=body)
    assert r.status_code == 201, r.text
    ff = r.json()
    conforms(ff, "FeedFilter")
    assert ff["rule"] == body["rule"] and ff["id"].startswith("ff_")
    assert err(client.post("/api/v1/feed-filters", headers=desk.read, json=body)) == (409, "filter_name_taken")
    assert client.post("/api/v1/feed-filters", headers=desk.read,
                       json={"name": "x", "rule": {"bbox": [5, 0, 1, 1]}}).status_code == 422
    assert client.post("/api/v1/feed-filters", headers=desk.read,
                       json={"name": "x", "rule": {"colour": "red"}}).status_code == 422

    got = feed(desk, filter_id=ff["id"])
    assert [i["body"]["hazard_type"] for i in got["items"]] == ["fire"]
    assert feed(desk, filter_id=ff["id"], q="wire")["items"] == []          # both apply

    lst = client.get("/api/v1/feed-filters", headers=desk.read).json()
    conforms(lst, "FeedFilterList")
    assert [f["id"] for f in lst["filters"]] == [ff["id"]]
    assert client.get("/api/v1/feed-filters", headers=peer.read).json() == {"filters": []}
    for method in ("GET", "PATCH", "DELETE"):
        r = client.request(method, f"/api/v1/feed-filters/{ff['id']}", headers=peer.read,
                           json={"name": "mine"} if method == "PATCH" else None)
        assert err(r) == (404, "not_found"), method
    assert err(client.get("/api/v1/feed", headers=peer.read, params={"filter_id": ff["id"]})) == (404, "not_found")

    r = client.patch(f"/api/v1/feed-filters/{ff['id']}", headers=desk.read, json={"rule": {"q": "wire"}})
    assert r.status_code == 200 and r.json()["name"] == "Big ones" and r.json()["rule"] == {"q": "wire"}
    assert r.json()["updated_at"] >= ff["updated_at"]
    assert client.get(f"/api/v1/feed-filters/{ff['id']}", headers=desk.read).json()["rule"] == {"q": "wire"}
    assert client.delete(f"/api/v1/feed-filters/{ff['id']}", headers=desk.read).status_code == 204
    assert client.delete(f"/api/v1/feed-filters/{ff['id']}", headers=desk.read).status_code == 404


# ---- who sees what ---------------------------------------------------------------------------------------


def _item(superuser, org, type_: str, headline: str, *, user=None, refs="{}", lon=None, lat=None) -> int:
    """An item put in by hand, far above the module's real seqs, for the checks of what each role sees."""
    seq = 10**12 + uuid.uuid4().int % 10**9
    superuser.execute(
        """INSERT INTO app.feed_item (org_id, seq, type, severity, geom, user_id, refs, headline)
           VALUES (%s, %s, %s, 'info', CASE WHEN %s::float8 IS NULL THEN NULL
                   ELSE ST_SetSRID(ST_MakePoint(%s, %s), 4326)::geography END, %s, %s, %s)""",
        (org, seq, type_, lon, lon, lat, user, refs, headline))
    return seq


def test_columns_and_rows_by_role(client, org_s, superuser):
    worker = Caller(client, "S")
    w = me(worker)
    roles = {r: Caller(client, "S", (r,)) for r in ("dispatcher", "supervisor", "admin", "auditor")}
    tag = uuid.uuid4().hex[:8]
    rep = _item(superuser, org_s["id"], "report_submitted", f"report {tag}", user=w["id"], lon=LON, lat=LAT,
                refs='{"report_id": "rpt_1", "session_id": "ses_1"}')
    bg = _item(superuser, org_s["id"], "break_glass", f"glass {tag}", user=w["id"])
    for role, c in roles.items():
        got = {i["seq"]: i for i in feed(c, q=tag)["items"]}
        assert (got[rep]["audio_session_id"] == "ses_1") == (role in ("supervisor", "admin")), role
        assert got[rep]["links"] == {"report": "/api/v1/reports/rpt_1"}
        assert (bg in got) == (role in ("admin", "auditor")), role
    assert err(client.get("/api/v1/feed", headers=worker.read)) == (403, "forbidden")
    assert err(client.get("/api/v1/feed-filters", headers=worker.read)) == (403, "forbidden")


def test_territory_and_guests(client, org_s, superuser):
    tag = uuid.uuid4().hex[:8]
    org = org_s["id"]
    ter = superuser.execute("INSERT INTO app.territory (org_id, name, geom) VALUES (%s, %s, ST_Multi("
                            "ST_MakeEnvelope(%s, %s, %s, %s, 4326))::geography) RETURNING id",
                            (org, f"T {tag}", LON - 0.01, LAT - 0.01, LON + 0.01, LAT + 0.01)).fetchone()[0]
    local, guest = Caller(client, "S", ("dispatcher",)), Caller(client, "S", ("supervisor",))
    lu, gu = me(local), me(guest)
    superuser.execute("INSERT INTO app.user_access (org_id, user_id, work_functions, territory_ids) "
                      "VALUES (%s, %s, '{}', %s)", (org, lu["id"], [ter]))
    superuser.execute("INSERT INTO app.user_access (org_id, user_id, work_functions, expires_at) "
                      "VALUES (%s, %s, '{}', now() + interval '1 day')", (org, gu["id"]))
    inside = _item(superuser, org, "fault_filed", f"in {tag}", lon=LON, lat=LAT)
    outside = _item(superuser, org, "fault_filed", f"out {tag}", lon=LON + 1, lat=LAT)
    nowhere = _item(superuser, org, "transcript_verified", f"nowhere {tag}")
    mine = _item(superuser, org, "transcript_verified", f"mine {tag}", user=lu["id"])
    guests = _item(superuser, org, "fault_filed", f"guest {tag}", user=gu["id"], lon=LON + 1, lat=LAT)
    seqs = lambda c: {i["seq"] for i in feed(c, q=tag)["items"]}  # noqa: E731
    assert seqs(local) == {inside, mine}                  # no place and not about them: hidden
    assert seqs(guest) == {guests}                        # a guest: only about themself
    assert seqs(Caller(client, "S", ("supervisor",))) == {inside, outside, nowhere, mine, guests}


# ---- the producers ---------------------------------------------------------------------------------------


def test_scouter_state_items_follow_d1(client, org_s, superuser, pg):
    desk = Caller(client, "S", ("dispatcher",))
    set_tenant(org_s["slug"], pg["migrate"], {"live_positions": False})
    off = Caller(client, "S")
    dev = off.enrol()
    assert put(off, dev, "available", Clock()(), position=PHONE_FIX).status_code == 200
    uid = uid_of(superuser, dev)
    item = ours(feed(desk, types="scouter_state"), uid)[0]
    assert item["headline"] == f"{me(off)['display_name']} is available" and item["geometry"] is None
    assert item["body"]["state"] == "available"

    set_tenant(org_s["slug"], pg["migrate"], {"live_positions": True})
    try:
        on = Caller(client, "S")
        dev = on.enrol()
        at = Clock()
        fix = {**PHONE_FIX, "fix_at": datetime.now(UTC).isoformat()}
        r = put(on, dev, "unavailable", at(), reason="break", position=fix)
        assert r.status_code == 200, r.text
        uid = uid_of(superuser, dev)
        item = ours(feed(desk, types="scouter_state"), uid)[0]
        assert item["headline"].endswith("is unavailable (break)")
        assert item["geometry"]["type"] == "Point"
        assert put(on, dev, "available", at(), position=fix).status_code == 200   # within 10 s: no item yet
        assert len(ours(feed(desk, types="scouter_state"), uid)) == 1
    finally:
        set_tenant(org_s["slug"], pg["migrate"], {"live_positions": False})


def test_weather_and_break_glass_items(client, org_s):
    boss, admin_, worker = Caller(client, "S", ("supervisor",)), Caller(client, "S", ("admin",)), Caller(client, "S")
    tag = uuid.uuid4().hex[:8]
    r = client.post("/api/v1/weather-layers", headers=boss.read, json=layer_body(tag))
    assert r.status_code == 201, r.text
    wx = r.json()
    item = [i for i in feed(admin_, types="weather_alert")["items"] if i["refs"]["weather_layer_id"] == wx["id"]][0]
    assert item["headline"] == "Weather: High wind warning (warning area)" and item["severity"] == "medium"
    assert item["geometry"]["type"] == "Polygon" and item["links"] == {"weather_layer": f"/api/v1/weather-layers/{wx['id']}"}

    r = client.post("/api/v1/break-glass", headers=worker.read,
                    json={"role": "supervisor", "reason": "storm night, the supervisor is unreachable", "minutes": 30})
    assert r.status_code == 201, r.text
    w = me(worker)
    item = ours(feed(admin_, types="break_glass"), w["id"])[0]
    assert item["headline"] == f"{w['display_name']} asked for the supervisor role for 30 min"
    assert (item["severity"], item["refs"]["break_glass_id"]) == ("high", r.json()["id"])


def test_a_checked_transcript_and_its_report_are_items(pclient, pg, store, org_p, superuser):  # noqa: F811
    c = Caller(pclient, org="P")
    sid = transcribed(c, pg, store, org_p)
    assert submit(c, sid, HEARD).status_code == 202
    extract(pg, store, org_p, sid)   # the extraction the check queued
    rows = superuser.execute("SELECT type, headline, refs FROM app.feed_item WHERE org_id = %s "
                             "AND refs->>'session_id' = %s ORDER BY seq", (org_p, sid)).fetchall()
    assert [t for t, _, _ in rows][:1] == ["transcript_verified"]
    assert rows[0][1].endswith("checked a transcript")
    assert "report_submitted" in [t for t, _, _ in rows]
    rep = [r for r in rows if r[0] == "report_submitted"][0]
    assert rep[2]["report_id"] and ": " in rep[1]



def test_a_reports_own_dispatcher_headline_is_its_feed_line(pclient, pg, store, org_p, superuser):  # noqa: F811
    """T7.27: the model's one line for the dispatcher, under the report's fields, heads its feed item."""
    import asyncio

    from psycopg.rows import dict_row

    from fieldvoice_api import feed as feed_mod
    c = Caller(pclient, org="P")
    sid = transcribed(c, pg, store, org_p)
    assert submit(c, sid, HEARD).status_code == 202
    extract(pg, store, org_p, sid)
    rid = superuser.execute("SELECT id FROM app.report WHERE session_id = %s LIMIT 1", (sid,)).fetchone()[0]
    line = f"Wire down on Maple, road blocked {uuid.uuid4().hex[:6]}"
    superuser.execute("UPDATE app.report SET body = jsonb_set(body, '{fields,dispatcher_headline}', to_jsonb(%s::text)) "
                      "WHERE id = %s", (line, rid))

    async def go():
        async with await psycopg.AsyncConnection.connect(pg["app"], row_factory=dict_row) as a:
            async with a.transaction():
                await a.execute("SELECT set_config('app.org_id', %s, true)", (str(org_p),))
                await feed_mod.report_submitted(a, org_p, [rid])

    asyncio.run(go())
    heads = [r[0] for r in superuser.execute("SELECT headline FROM app.feed_item WHERE org_id = %s "
                                             "AND type = 'report_submitted' AND refs->>'report_id' = %s ORDER BY seq",
                                             (org_p, rid)).fetchall()]
    assert heads[-1] == line and ": " in heads[0]   # the first, written before, kept its template

# ---- the stream ------------------------------------------------------------------------------------------


def test_the_stream_sends_items_whole_and_through_a_saved_filter(server, client, org_s):  # noqa: F811
    desk = Caller(client, "S", ("dispatcher",))
    worker = Caller(client, "S")
    s = Sse(server, "/events/dashboard?feed=1", desk.read)
    assert s.next()["event"] == "ready"
    f = fault(worker, lon=LON + 2)
    got = s.syncs_for()
    assert [x.get("event") for x in got] == ["feed", None]
    assert got[0]["data"]["t"] == "feed" and got[0]["data"]["item"]["refs"]["flag_id"] == f["id"]
    conforms(got[0]["data"]["item"], "FeedItem")
    assert got[1]["data"] == {"t": "sync", "type": "hazard_flag"}
    s.close()

    ff = client.post("/api/v1/feed-filters", headers=desk.read,
                     json={"name": "Weather", "rule": {"types": ["weather_alert"]}}).json()
    s = Sse(server, f"/events/dashboard?filter_id={ff['id']}", desk.read)
    s.next()
    fault(worker, lon=LON + 2)
    assert [x["data"] for x in s.syncs_for()] == [{"t": "sync", "type": "hazard_flag"}]   # filtered out
    s.close()
    r = client.get("/api/v1/events/dashboard", headers=desk.read, params={"filter_id": "ff_" + "0" * 32})
    assert err(r) == (404, "not_found")
    auditor = Caller(client, "S", ("auditor",))
    s = Sse(server, "/events/dashboard?feed=1", auditor.read)
    assert s.next()["event"] == "ready"
    s.close()


# ---- retention -------------------------------------------------------------------------------------------


def test_retention_deletes_old_scouter_state_items_with_the_trail(client, org_s, superuser, pg):
    import asyncio

    from psycopg.rows import dict_row
    org = org_s["id"]
    old = datetime.now(UTC) - timedelta(days=40)
    tag = uuid.uuid4().hex[:8]
    state = _item(superuser, org, "scouter_state", f"state {tag}")
    kept = _item(superuser, org, "fault_filed", f"fault {tag}")
    superuser.execute("UPDATE app.feed_item SET at = %s WHERE org_id = %s AND seq = ANY(%s)", (old, org, [state, kept]))

    async def go():
        async with await psycopg.AsyncConnection.connect(pg["app"], row_factory=dict_row) as c:
            async with c.transaction():
                await c.execute("SELECT set_config('app.org_id', %s, true)", (str(org),))
                return await retention.run_type(c, None, org, "trail", 30)

    receipt = asyncio.run(go())
    assert receipt["failed"] == 0 and receipt["deleted"] >= 1
    left = {r[0] for r in superuser.execute("SELECT seq FROM app.feed_item WHERE org_id = %s AND seq = ANY(%s)",
                                            (org, [state, kept])).fetchall()}
    assert left == {kept}


@pytest.fixture(autouse=True)
def _no_open_access(org_s, superuser):
    """Each test's access rows are its own."""
    yield
    superuser.execute("DELETE FROM app.user_access WHERE org_id = %s", (org_s["id"],))
