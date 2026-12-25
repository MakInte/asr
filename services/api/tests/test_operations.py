"""Storm events, crews and work orders with ETR (plan 3.3), in their own org (org-w). All synthetic."""

from __future__ import annotations

import pytest

from fieldvoice_api import admin

from .conftest import Caller, allow_shift_trail


@pytest.fixture(scope="module")
def org_w(pg):
    org = admin.seed_org("org-w", "Org W", "kc-org-w", url=pg["migrate"])
    admin.require_dpop("org-w", False, url=pg["migrate"])
    allow_shift_trail("org-w", pg["migrate"])
    return org


@pytest.fixture(scope="module")
def people(client, org_w):
    sup, a1, a2, b1 = (Caller(client, org="W", roles=("supervisor",)), Caller(client, org="W"), Caller(client, org="W"),
                       Caller(client, org="W"))
    for c in (sup, a1, a2, b1):   # first call provisions the user
        assert client.get("/api/v1/config", headers=c.read).status_code == 200
    users = {u["display_name"]: u["id"] for u in client.get("/api/v1/users", headers=sup.read).json()["users"]}
    return {"sup": sup, "a1": a1, "a2": a2, "b1": b1, "ids": {k: users[c.sub] for k, c in
                                                             (("a1", a1), ("a2", a2), ("b1", b1), ("sup", sup))}}


def fault(c: Caller, lon: float) -> str:
    r = c.client.post("/api/v1/hazard-flags", headers=c.read, json={
        "hazard_type": "tree_on_line", "severity": "high", "point": {"type": "Point", "coordinates": [lon, 41.5]},
        "confirm_new": True})
    assert r.status_code == 201, r.text
    return r.json()["id"]


@pytest.fixture(scope="module")
def setup_(client, people):
    sup = people["sup"]
    storm = client.post("/api/v1/storm-events", headers=sup.read, json={"name": "Ice storm"}).json()
    ids = {}
    for name in ("Line 1", "Line 2"):
        r = client.post("/api/v1/crews", headers=sup.read, json={"name": name, "storm_event_id": storm["id"]})
        assert r.status_code == 201, r.text
        ids[name] = r.json()["id"]
    put = lambda crew, who, lead=False: client.put(  # noqa: E731
        f"/api/v1/crews/{crew}/members/{people['ids'][who]}", headers=sup.read, json={"lead": lead})
    assert put(ids["Line 1"], "a1", True).status_code == 200
    assert put(ids["Line 1"], "a2").status_code == 200
    assert put(ids["Line 2"], "b1", True).status_code == 200
    return {"storm": storm, "crew_a": ids["Line 1"], "crew_b": ids["Line 2"]}


def test_storm_events_open_and_close_by_supervisors(client, people):
    sup, worker = people["sup"], people["a1"]
    assert client.post("/api/v1/storm-events", headers=worker.read, json={"name": "x"}).status_code == 403
    r = client.post("/api/v1/storm-events", headers=sup.read, json={"name": "Drill", "exercise": True})
    assert r.status_code == 201 and r.json()["exercise"] is True and r.json()["status"] == "active"
    sid = r.json()["id"]
    assert sid in [s["id"] for s in client.get("/api/v1/storm-events", headers=worker.read,
                                               params={"status": "active"}).json()["storm_events"]]
    assert client.post(f"/api/v1/storm-events/{sid}/closure", headers=sup.read).status_code == 428
    closed = client.post(f"/api/v1/storm-events/{sid}/closure", headers={**sup.read, "If-Match": '"1"'})
    assert closed.status_code == 200 and closed.json()["status"] == "closed" and closed.json()["ended_at"]
    again = client.post(f"/api/v1/storm-events/{sid}/closure", headers={**sup.read, "If-Match": '"2"'})
    assert (again.status_code, again.json()["code"]) == (409, "invalid_transition")


def test_crews_have_members_one_crew_at_a_time(client, people, setup_):
    sup, a2 = people["sup"], people["a2"]
    mine = client.get("/api/v1/crews/mine", headers=people["a1"].read).json()
    assert mine["id"] == setup_["crew_a"] and [m["lead"] for m in mine["members"]] == [True, False]
    other = client.post("/api/v1/crews", headers=sup.read, json={"name": "Spare"}).json()
    r = client.put(f"/api/v1/crews/{other['id']}/members/{people['ids']['a2']}", headers=sup.read, json={})
    assert [m["user_id"] for m in r.json()["members"]] == [people["ids"]["a2"]]
    a = client.get(f"/api/v1/crews/{setup_['crew_a']}", headers=sup.read).json()
    assert [m["user_id"] for m in a["members"]] == [people["ids"]["a1"]]   # moved, not on both
    back = client.put(f"/api/v1/crews/{setup_['crew_a']}/members/{people['ids']['a2']}", headers=sup.read, json={})
    assert len(back.json()["members"]) == 2
    assert client.delete(f"/api/v1/crews/{other['id']}/members/{people['ids']['a2']}",
                         headers=sup.read).status_code == 404   # already left when moved back
    assert client.post("/api/v1/crews", headers=a2.read, json={"name": "Mine"}).status_code == 403
    assert client.post("/api/v1/crews", headers=sup.read, json={"name": "X", "storm_event_id": "stm_" + "0" * 32}
                       ).status_code == 422
    users = client.get("/api/v1/users", headers=sup.read).json()["users"]
    assert next(u for u in users if u["id"] == people["ids"]["a1"])["crew_id"] == setup_["crew_a"]
    assert client.get("/api/v1/users", headers=a2.read).status_code == 403


def test_a_work_order_is_assigned_with_its_faults_and_keeps_its_etr_history(client, people, setup_, superuser, org_w):
    sup, a1 = people["sup"], people["a1"]
    f1, f2 = fault(a1, -88.01), fault(a1, -88.02)
    since = superuser.execute("SELECT coalesce(max(seq), 0) FROM app.event WHERE org_id = %s", (org_w,)).fetchone()[0]
    r = client.post("/api/v1/work-orders", headers=sup.read, json={
        "flag_ids": [f1, f2], "storm_event_id": setup_["storm"]["id"], "crew_id": setup_["crew_a"], "priority": 2,
        "etr": "2026-12-20T18:00:00Z", "note": "two trees on Elm"})
    assert r.status_code == 201, r.text
    wo = r.json()
    assert (wo["status"], wo["version"], wo["etr"]) == ("assigned", 1, "2026-12-20T18:00:00+00:00")
    assert sorted(f["id"] for f in wo["flags"]) == sorted([f1, f2]) and {f["status"] for f in wo["flags"]} == {"assigned"}
    told = superuser.execute("SELECT DISTINCT audience, user_id::text FROM app.event WHERE org_id = %s AND seq > %s "
                             "AND type = 'work_order'", (org_w, since)).fetchall()
    assert ("device", people["ids"]["a1"]) in told and ("device", people["ids"]["b1"]) not in told
    assert ("dashboard", None) in told

    path = f"/api/v1/work-orders/{wo['id']}"
    assert client.patch(path, headers=sup.read, json={"etr": "2026-12-20T20:00:00Z"}).status_code == 428
    r = client.patch(path, headers={**sup.read, "If-Match": '"1"'},
                     json={"etr": "2026-12-20T20:00:00Z", "reason": "second tree is bigger"})
    assert r.status_code == 200 and r.json()["version"] == 2
    stale = client.patch(path, headers={**sup.read, "If-Match": '"1"'}, json={"priority": 1})
    assert (stale.status_code, stale.json()["code"]) == (412, "precondition_failed")
    r = client.patch(path, headers={**sup.read, "If-Match": '"2"'}, json={"clear_etr": True})
    etrs = [rev["changes"]["etr"] for rev in r.json()["revisions"] if "etr" in rev["changes"]]
    assert etrs == [[None, "2026-12-20T18:00:00+00:00"], ["2026-12-20T18:00:00+00:00", "2026-12-20T20:00:00+00:00"],
                    ["2026-12-20T20:00:00+00:00", None]]
    assert r.json()["revisions"][1]["changes"]["reason"] == [None, "second tree is bigger"]


def test_only_the_assigned_crew_moves_its_work_order_and_others_dont_see_it(client, people, setup_):
    sup, a1, b1 = people["sup"], people["a1"], people["b1"]
    wo = client.post("/api/v1/work-orders", headers=sup.read, json={
        "flag_ids": [fault(a1, -88.03)], "crew_id": setup_["crew_a"]}).json()
    path = f"/api/v1/work-orders/{wo['id']}"
    assert client.get(path, headers=b1.read).status_code == 404
    assert wo["id"] not in [w["id"] for w in client.get("/api/v1/work-orders", headers=b1.read).json()["work_orders"]]
    assert wo["id"] in [w["id"] for w in client.get("/api/v1/work-orders", headers=a1.read).json()["work_orders"]]
    r = client.patch(path, headers={**b1.read, "If-Match": '"1"'}, json={"etr": "2026-12-21T00:00:00Z"})
    assert r.status_code == 404   # another crew doesn't see it
    r = client.patch(path, headers={**a1.read, "If-Match": '"1"'}, json={"priority": 1})
    assert r.status_code == 403   # priority stays a supervisor's call
    r = client.patch(path, headers={**a1.read, "If-Match": '"1"'}, json={"status": "complete"})
    assert (r.status_code, r.json()["code"]) == (409, "invalid_transition")
    r = client.patch(path, headers={**a1.read, "If-Match": '"1"'}, json={"status": "in_progress"})
    assert r.status_code == 200 and r.json()["status"] == "in_progress"
    r = client.patch(path, headers={**a1.read, "If-Match": '"2"'}, json={"status": "cancelled"})
    assert r.status_code == 403   # cancelling is a supervisor's call
    r = client.patch(path, headers={**a1.read, "If-Match": '"2"'}, json={"status": "complete"})
    assert r.status_code == 200 and r.json()["status"] == "complete"
    r = client.patch(path, headers={**sup.read, "If-Match": '"3"'}, json={"status": "assigned"})
    assert (r.status_code, r.json()["code"]) == (409, "invalid_transition")
    listed = client.get("/api/v1/work-orders", headers=sup.read, params={"status": "complete", "crew_id": setup_["crew_a"]})
    assert wo["id"] in [w["id"] for w in listed.json()["work_orders"]]


def test_work_orders_refuse_unknown_faults_and_crews_and_open_ones_can_be_assigned_later(client, people, setup_):
    sup, a1 = people["sup"], people["a1"]
    r = client.post("/api/v1/work-orders", headers=sup.read, json={"flag_ids": ["flt_" + "0" * 32]})
    assert (r.status_code, r.json()["code"]) == (422, "unknown_flag")
    f = fault(a1, -88.04)
    r = client.post("/api/v1/work-orders", headers=sup.read, json={"flag_ids": [f], "crew_id": "crw_" + "0" * 32})
    assert (r.status_code, r.json()["code"]) == (422, "unknown_crew")
    wo = client.post("/api/v1/work-orders", headers=sup.read, json={"flag_ids": [f]}).json()
    assert wo["status"] == "open" and wo["flags"][0]["status"] == "reported"
    assert client.post("/api/v1/work-orders", headers=a1.read, json={"flag_ids": [f]}).status_code == 403
    r = client.patch(f"/api/v1/work-orders/{wo['id']}", headers={**sup.read, "If-Match": '"1"'},
                     json={"crew_id": setup_["crew_b"], "add_flag_ids": [fault(a1, -88.05)]})
    assert r.status_code == 200, r.text
    assert r.json()["status"] == "assigned" and len(r.json()["flags"]) == 2
    assert {x["status"] for x in r.json()["flags"]} == {"assigned"}
    assert [w["id"] for w in client.get("/api/v1/work-orders", headers=sup.read, params={"flag_id": f}).json()[
        "work_orders"]] == [wo["id"]]


def test_the_assigned_crew_sets_and_clears_its_etr_while_open(client, people, setup_):
    """APP-GDE-2 (T6.19): "the crew or a supervisor sets an ETR"; every change is a revision."""
    sup, a2 = people["sup"], people["a2"]
    wo = client.post("/api/v1/work-orders", headers=sup.read, json={
        "flag_ids": [fault(a2, -88.05)], "crew_id": setup_["crew_a"]}).json()
    path = f"/api/v1/work-orders/{wo['id']}"
    r = client.patch(path, headers={**a2.read, "If-Match": '"1"'},
                     json={"etr": "2026-12-21T02:00:00Z", "reason": "by voice"})
    assert r.status_code == 200, r.text
    assert r.json()["etr"] == "2026-12-21T02:00:00+00:00"
    last = r.json()["revisions"][-1]
    assert last["actor"] == people["ids"]["a2"]
    assert last["changes"]["etr"] == [None, "2026-12-21T02:00:00+00:00"]
    r = client.patch(path, headers={**a2.read, "If-Match": '"2"'}, json={"clear_etr": True})
    assert r.status_code == 200 and r.json()["etr"] is None
    r = client.patch(path, headers={**a2.read, "If-Match": '"3"'}, json={"status": "in_progress"})
    r = client.patch(path, headers={**a2.read, "If-Match": '"4"'}, json={"status": "complete"})
    assert r.json()["status"] == "complete"
    r = client.patch(path, headers={**a2.read, "If-Match": '"5"'}, json={"etr": "2026-12-21T03:00:00Z"})
    assert (r.status_code, r.json()["code"]) == (409, "invalid_transition")
