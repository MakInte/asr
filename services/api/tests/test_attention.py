"""The attention rules (attention.py): fixtures without a database, then `/attention` and the queue's `crew`
filter and `circuit` over an org of their own. All synthetic."""

from __future__ import annotations

import uuid
from datetime import datetime, timedelta, timezone

import psycopg
import pytest

from fieldvoice_api import admin, config
from fieldvoice_api.attention import Limits, evaluate, span

from .conftest import ORG_CLAIMS, Caller, set_tenant

NOW = datetime(2026, 12, 24, 12, 0, tzinfo=timezone.utc)
LIMITS = Limits()


def ago(minutes: float) -> datetime:
    return NOW - timedelta(minutes=minutes)


def fault(n: int, minutes: float = 5, severity: str = "high", **over) -> dict:
    return {"id": f"flt_{n:032x}", "hazard_type": "wire_down", "severity": severity, "status": "reported", "lon": -87.0,
            "lat": 41.0 + n * 0.1, "created_at": ago(minutes), "asset_id": None, "group_id": None, "circuit": None,
            "work_order_id": None, "order_status": None, "crew_id": None, "crew_name": None, "etr": None,
            "order_updated_at": None, "assigned_at": None, "crew_update_at": None, "on_shift": 0, "heartbeat_at": None, **over}


def on_order(n: int, minutes: float, assigned: float, updated: float | None = None, **over) -> dict:
    return fault(n, minutes, **{"status": "assigned", "work_order_id": "wo_1", "order_status": "assigned", "crew_id": "crw_1",
                                "crew_name": "Line 1", "assigned_at": ago(assigned), "order_updated_at": ago(assigned),
                                "crew_update_at": None if updated is None else ago(updated), "on_shift": 2,
                                "heartbeat_at": ago(1), **over})


def rules(faults, limits=LIMITS):
    return [(i["rule"], len(i["faults"])) for i in evaluate(faults, limits, NOW)]


def test_the_limits_come_from_the_settings():
    assert Limits.of(config.defaults()) == LIMITS


@pytest.mark.parametrize("minutes,text", [(0.5, "0 min"), (47, "47 min"), (60, "1 h"), (125, "2 h 5 min"), (3000, "2 days")])
def test_spans_read_as_words(minutes, text):
    assert span(timedelta(minutes=minutes)) == text


def test_an_urgent_fault_without_a_crew_is_listed_from_the_limit_on():
    assert rules([fault(1, 29)]) == []
    [i] = evaluate([fault(1, 30, "critical")], LIMITS, NOW)
    assert (i["rule"], i["severity"], i["since"], i["crew"]) == ("unassigned", "critical", ago(30), None)
    assert i["reason"] == "No crew for 30 min. The limit for critical and high faults is 30 min."
    assert rules([fault(1, 500, "medium"), fault(2, 500, "low")]) == [], "only critical and high"
    open_order = dict(work_order_id="wo_1", order_status="open", order_updated_at=ago(60))
    assert rules([fault(1, 60, **open_order)]) == [("unassigned", 1)], "a work order nobody has yet"
    assert rules([on_order(1, 60, 10)]) == []


def test_a_fault_left_open_when_its_work_order_was_completed_is_listed():
    left = on_order(1, 300, 200, 40, order_status="complete", order_updated_at=ago(40), etr=ago(60))
    [i] = evaluate([left], LIMITS, NOW)
    assert i["rule"] == "unassigned" and i["reason"].startswith("Still open 40 min after its work order was completed")
    assert rules([{**left, "order_updated_at": ago(10)}]) == [], "the crew may be about to close it"


def test_a_silent_crew_is_one_item_for_its_work_order():
    assert rules([on_order(1, 400, 119)]) == []
    assert rules([on_order(1, 400, 300, 20)]) == [], "it has given an update"
    [i] = evaluate([on_order(1, 400, 150), on_order(2, 400, 150, severity="critical")], LIMITS, NOW)
    assert (i["rule"], i["severity"], i["work_order_id"], i["crew"]) == (
        "crew_silent", "critical", "wo_1", {"id": "crw_1", "name": "Line 1"})
    assert [f["severity"] for f in i["faults"]] == ["critical", "high"], "worst first"
    assert i["reason"] == ("No update from Line 1 since it got the work order 2 h 30 min ago; "
                           "their phones are connected.")


@pytest.mark.parametrize("phones,text", [
    (dict(on_shift=0, heartbeat_at=None), "no phone of theirs is on shift"),
    (dict(on_shift=1, heartbeat_at=None), "their phones have never checked in"),
    (dict(on_shift=1, heartbeat_at=ago(200)), "their phones last checked in 3 h 20 min ago")])
def test_a_silent_crews_item_says_whether_its_phones_are_reachable(phones, text):
    [i] = evaluate([on_order(1, 400, 300, 130, **phones)], LIMITS, NOW)
    assert i["reason"] == f"No update from Line 1 for 2 h 10 min; {text}."


def test_a_passed_restore_time_is_listed_once_per_work_order():
    assert rules([on_order(1, 90, 60, 5, etr=NOW + timedelta(minutes=1))]) == []
    [i] = evaluate([on_order(n, 90, 60, 5, etr=ago(20)) for n in (1, 2)], LIMITS, NOW)
    assert (i["rule"], i["since"]) == ("etr_overdue", ago(20))
    assert i["reason"] == "The restore time passed 20 min ago and 2 faults are still open."


def test_new_faults_on_one_circuit_are_a_cluster():
    a, b = {"id": "ast_a", "name": "CKT-14A"}, {"id": "ast_b", "name": "CKT-9"}
    four = [fault(n, 10 + n, "medium", circuit=a) for n in range(4)]
    assert rules(four[:3] + [fault(9, 5, "medium", circuit=b)]) == []
    [i] = evaluate(four, LIMITS, NOW)
    assert (i["rule"], i["circuit"], i["since"]) == ("fault_cluster", a, ago(13))
    assert i["reason"] == "4 faults filed on CKT-14A in the last 60 min. They may share a cause."
    assert rules([*four[:3], fault(9, 61, "medium", circuit=a)]) == [], "one is older than the window"
    assert rules([{**f, "group_id": "grp_1"} for f in four]) == [], "already linked"
    assert rules([{**f, "group_id": "grp_1"} for f in four[:3]] + four[3:]) == [("fault_cluster", 4)]
    assert rules([on_order(n, 20, 10, severity="medium", circuit=a) for n in range(4)]) == [], "already on one work order"


def test_new_faults_close_together_on_no_known_circuit_are_a_cluster():
    row = [fault(n, 10, "low", lat=41.0 + n * 0.006) for n in range(4)]   # about 0.41 mi apart
    assert rules(row) == [("fault_cluster", 4)]
    [i] = evaluate(row, LIMITS, NOW)
    assert i["circuit"] is None and "within 0.5 mi of each other" in i["reason"]
    assert rules([*row[:3], fault(4, 10, "low", lat=41.04)]) == []
    assert rules([*row[:3], {**row[3], "lon": -87.02}]) == [], "about 1 mi east"
    assert rules(row, Limits(cluster_radius_mi=0.4)) == []


def test_the_worst_comes_first_then_the_longest_waiting():
    got = evaluate([fault(1, 40), fault(2, 90), fault(3, 35, "critical")], LIMITS, NOW)
    assert [i["faults"][0]["id"][-1] for i in got] == ["3", "2", "1"]


# ---- the API ----------------------------------------------------------------------------------------------------


@pytest.fixture(scope="module")
def world(client, pg):
    """An org with a supervisor, a crew of one, a feeder with two poles and a pole on no feeder."""
    slug = f"org-att-{uuid.uuid4().hex[:8]}"
    ORG_CLAIMS["ATT"] = {slug: {"id": f"kc-{slug}"}}
    org = admin.seed_org(slug, "Org T", f"kc-{slug}", url=pg["migrate"])
    admin.require_dpop(slug, False, url=pg["migrate"])
    boss, hand = Caller(client, org="ATT", roles=("supervisor",)), Caller(client, org="ATT")
    for c in (boss, hand):
        assert client.get("/api/v1/config", headers=c.read).status_code == 200
    ids = {u["display_name"]: u["id"] for u in client.get("/api/v1/users", headers=boss.read).json()["users"]}
    crew = client.post("/api/v1/crews", headers=boss.read, json={"name": "Line 1"}).json()["id"]
    assert client.put(f"/api/v1/crews/{crew}/members/{ids[hand.sub]}", headers=boss.read, json={"lead": True}).status_code == 200
    with psycopg.connect(pg["super"], autocommit=True) as su:
        def asset(kind, name, parent=None):
            return su.execute("INSERT INTO app.asset (org_id, source, external_id, asset_type, name, parent_id) VALUES "
                              "(%s, 'gis', %s, %s, %s, %s) RETURNING id", (org, uuid.uuid4().hex, kind, name, parent)).fetchone()[0]
        sub = asset("substation", "Oak")
        feeder = asset("feeder", "CKT-14A", asset("circuit", "Upstream", sub))
        poles = [asset("pole", f"P-{n}", feeder) for n in (1, 2)]
        lone = asset("pole", "P-3", sub)
    yield {"org": org, "slug": slug, "boss": boss, "hand": hand, "crew": crew, "feeder": feeder, "poles": poles, "lone": lone}
    del ORG_CLAIMS["ATT"]


@pytest.fixture
def storm(client, world):
    """Each test looks at a storm of its own."""
    r = client.post("/api/v1/storm-events", headers=world["boss"].read, json={"name": "Attention"})
    return r.json()["id"]


@pytest.fixture
def file(client, world, storm, superuser):
    """Files a fault in the storm, `age` minutes ago."""
    def make(age=0, severity="high", asset=None, at=(-87.0, 41.0)) -> str:
        r = client.post("/api/v1/hazard-flags", headers=world["boss"].read, json={
            "hazard_type": "tree_on_line", "severity": severity, "confirm_new": True,
            "point": {"type": "Point", "coordinates": list(at)}})
        assert r.status_code == 201, r.text
        superuser.execute("UPDATE app.hazard_flag SET storm_event_id = %s, asset_id = %s, "
                          "created_at = now() - make_interval(mins => %s) WHERE id = %s", (storm, asset, age, r.json()["id"]))
        return r.json()["id"]
    return make


def get(client, world, path, **params):
    r = client.get(f"/api/v1/{path}", headers=world["boss"].read, params=params)
    assert r.status_code == 200, r.text
    return r.json()


def assign(client, world, superuser, flags, minutes_ago=0, **more) -> str:
    r = client.post("/api/v1/work-orders", headers=world["boss"].read,
                    json={"flag_ids": flags, "crew_id": world["crew"], **more})
    assert r.status_code == 201, r.text
    wo = r.json()["id"]
    superuser.execute("UPDATE app.entity_revision SET created_at = now() - make_interval(mins => %s) WHERE entity_id = %s",
                      (minutes_ago, wo))
    return wo


def test_the_list_follows_a_fault_from_no_crew_to_a_silent_one_to_an_update(client, world, storm, file, superuser):
    fid = file(45, "critical")
    listed = lambda: get(client, world, "attention", storm_event_id=storm)   # noqa: E731
    queue = lambda **kw: [f["id"] for f in get(client, world, "queue", storm_event_id=storm, **kw)["flags"]]   # noqa: E731
    [i] = listed()["items"]
    assert (i["rule"], i["id"], i["faults"][0]["id"]) == ("unassigned", f"unassigned:{fid}", fid)
    assert (queue(crew="none"), queue(crew="silent")) == ([fid], [])

    wo = assign(client, world, superuser, [fid], 130)
    [i] = listed()["items"]
    assert (i["rule"], i["work_order_id"], i["crew"]) == ("crew_silent", wo, {"id": world["crew"], "name": "Line 1"})
    assert "no phone of theirs is on shift" in i["reason"]
    assert (queue(crew="none"), queue(crew="silent")) == ([], [fid])
    [f] = get(client, world, "queue", storm_event_id=storm)["flags"]
    assert f["work_order"]["assigned_at"] and f["work_order"]["crew_update_at"] is None

    r = client.get(f"/api/v1/hazard-flags/{fid}", headers=world["hand"].read)
    r = client.post(f"/api/v1/hazard-flags/{fid}/transitions", headers={**world["hand"].read, "If-Match": r.headers["etag"]},
                    json={"to": "in_progress"})
    assert r.status_code == 200, r.text
    assert listed()["items"] == [] and queue(crew="silent") == []
    superuser.execute("UPDATE app.hazard_flag SET status = 'verified' WHERE id = %s", (fid,))
    assert (queue(), queue(flag_id=fid), queue(flag_id="flt_" + "0" * 32)) == ([], [fid], [])   # a link to a closed fault
    superuser.execute("UPDATE app.hazard_flag SET status = 'in_progress' WHERE id = %s", (fid,))
    [f] = get(client, world, "queue", storm_event_id=storm)["flags"]
    assert f["work_order"]["crew_update_at"] > f["work_order"]["assigned_at"]


def test_a_supervisors_change_is_not_the_crews_update(client, world, storm, file, superuser):
    wo = assign(client, world, superuser, [file(300)], 200)
    r = client.patch(f"/api/v1/work-orders/{wo}", headers={**world["boss"].read, "If-Match": '"1"'}, json={"priority": 1})
    assert r.status_code == 200, r.text
    assert [i["rule"] for i in get(client, world, "attention", storm_event_id=storm)["items"]] == ["crew_silent"]
    r = client.patch(f"/api/v1/work-orders/{wo}", headers={**world["hand"].read, "If-Match": '"2"'},
                     json={"etr": "2030-01-01T00:00:00Z"})
    assert r.status_code == 200, r.text
    assert get(client, world, "attention", storm_event_id=storm)["items"] == []


def test_a_passed_restore_time_stays_until_every_fault_is_fixed(client, world, storm, file, superuser):
    fid = file(90)
    assign(client, world, superuser, [fid], 10, etr=(datetime.now(timezone.utc) - timedelta(minutes=5)).isoformat())
    assert [i["rule"] for i in get(client, world, "attention", storm_event_id=storm)["items"]] == ["etr_overdue"]
    superuser.execute("UPDATE app.hazard_flag SET status = 'remediated' WHERE id = %s", (fid,))
    assert get(client, world, "attention", storm_event_id=storm)["items"] == []


def test_faults_know_their_nearest_feeder_and_cluster_on_it(client, world, storm, file, pg):
    ids = [file(5, "low", world["poles"][n % 2], (-87.0 - n * 0.1, 41.0)) for n in range(3)]
    other = file(5, "low", world["lone"], (-86.0, 41.0))
    by_id = {f["id"]: f["circuit"] for f in get(client, world, "queue", storm_event_id=storm)["flags"]}
    assert by_id == {**{i: {"id": world["feeder"], "name": "CKT-14A"} for i in ids}, other: None}
    assert get(client, world, "attention", storm_event_id=storm)["items"] == [], "three is under the default of four"
    set_tenant(world["slug"], pg["migrate"], {"attention_cluster_faults": 3})
    try:
        [i] = get(client, world, "attention", storm_event_id=storm)["items"]
    finally:
        set_tenant(world["slug"], pg["migrate"], {"attention_cluster_faults": 4})
    assert (i["rule"], i["circuit"]["name"], {f["id"] for f in i["faults"]}) == ("fault_cluster", "CKT-14A", set(ids))


def test_only_the_console_roles_and_only_their_org_see_it(client, world, storm, file):
    file(60)
    assert client.get("/api/v1/attention", headers=world["hand"].read).status_code == 403
    other = client.get("/api/v1/attention", headers=Caller(client, org="B", roles=("supervisor",)).read,
                       params={"storm_event_id": storm})
    assert other.status_code == 200 and other.json()["items"] == []


def test_any_report_from_the_crew_counts_as_word_from_it(client, world, storm, file, superuser):
    assign(client, world, superuser, [file(300)], 200)
    uid = superuser.execute("SELECT user_id FROM app.crew_member WHERE crew_id = %s", (world["crew"],)).fetchone()[0]

    def report(minutes: int) -> None:   # without its recording session, which this does not need
        superuser.execute("SET session_replication_role = replica")
        superuser.execute("INSERT INTO app.report (org_id, session_id, user_id, report_type, severity, review_state, body, created_at) "
                          "VALUES (%s, %s, %s, 'x', 'low', 'confirmed', '{}', now() - make_interval(mins => %s))",
                          (world["org"], uuid.uuid4().hex, uid, minutes))
        superuser.execute("SET session_replication_role = origin")
    report(250)
    assert len(get(client, world, "attention", storm_event_id=storm)["items"]) == 1, "sent before it got the work order"
    report(15)
    assert get(client, world, "attention", storm_event_id=storm)["items"] == []
    [f] = get(client, world, "queue", storm_event_id=storm)["flags"]
    assert f["work_order"]["crew_update_at"]
