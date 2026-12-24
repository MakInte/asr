"""The digest (situation.py): its lines from plain rows, then `/digest` over an org of its own. All synthetic."""

from __future__ import annotations

import uuid
from datetime import timedelta

import psycopg
import pytest

from fieldvoice_api import admin
from fieldvoice_api.attention import Limits, evaluate
from fieldvoice_api.situation import REFS, build

from .conftest import ORG_CLAIMS, Caller, set_tenant
from .test_attention import NOW, ago, fault, on_order

LIMITS, SINCE = Limits(), NOW - timedelta(hours=12)


def lines(faults=(), changed=(), done=(), reports=(), alerts=()) -> dict[str, dict]:
    faults = list(faults)
    got = build(faults, evaluate(faults, LIMITS, NOW), list(changed), list(done), list(reports), list(alerts), LIMITS, NOW, SINCE)
    assert len({x["key"] for x in got}) == len(got)
    return {x["key"]: x for x in got}


def moved(n: int, status: str, hours: float, filed: float = 100, fixed: float | None = None, severity="high") -> dict:
    return {"id": f"flt_{n:032x}", "severity": severity, "status": status, "created_at": ago(filed * 60),
            "status_at": ago(hours * 60), "fixed_at": ago((hours if fixed is None and status == "remediated" else fixed) * 60)
            if fixed is not None or status == "remediated" else None}


def report(n: int, hours: float, state="confirmed", urgent=False) -> dict:
    return {"id": f"rpt_{n:032x}", "severity": "low", "urgent": urgent, "review_state": state, "created_at": ago(hours * 60)}


def ids(x: dict) -> list[int]:
    return [int(r["id"][4:], 16) for r in x["refs"]]


def test_a_quiet_storm_says_so_and_nothing_else():
    got = lines()
    assert [(k, x["text"], x["refs"]) for k, x in got.items()] == [
        ("open.total", "No fault is open.", []),
        ("changes.none", "Nothing was filed, fixed, verified or reported in the last 12 h.", [])]


def test_open_faults_are_counted_by_severity_with_the_worst_first():
    got = lines([fault(1, severity="low"), fault(2), fault(3, severity="critical"), on_order(4, 60, 5)])
    assert got["open.total"]["text"] == "4 faults are open: 1 critical, 2 high, 1 low."
    assert ids(got["open.total"]) == [3, 4, 2, 1]
    assert (got["open.no_crew"]["text"], got["open.no_crew"]["count"]) == ("3 open faults have no crew: 1 critical, 1 high, 1 low.", 3)
    assert got["crews.working"]["text"] == "1 crew is on 1 open work order."
    assert lines([fault(1)])["open.total"]["text"] == "1 fault is open: 1 high."


def test_each_attention_rule_that_fired_is_one_line_with_its_faults():
    got = lines([fault(1, 45), fault(2, 95), on_order(3, 400, 150, etr=ago(20))]
                + [fault(n, 5, "low", circuit={"id": "ast_a", "name": "CKT-14A"}) for n in range(4, 8)])
    assert got["attention.unassigned"]["text"] == "2 critical or high faults have waited over 30 min for a crew; the longest for 1 h 35 min."
    assert ids(got["attention.unassigned"]) == [2, 1]
    assert got["attention.crew_silent"]["text"] == "1 work order has had no crew update for over 2 h (Line 1); the longest for 2 h 30 min."
    assert got["attention.etr_overdue"]["text"] == "1 restore time has passed with faults still open (Line 1); the oldest 20 min ago."
    assert got["attention.fault_cluster"]["text"] == "1 group of new faults may share a cause: 4 on CKT-14A."
    assert got["feeders.ast_a"]["text"] == "CKT-14A has 4 open faults: 4 low."


def test_changes_count_what_is_still_so():
    got = lines(changed=[moved(1, "remediated", 2), moved(2, "remediated", 20), moved(3, "verified", 1, fixed=3),
                         moved(4, "verified", 1, fixed=30), moved(5, "duplicate", 3), moved(6, "cancelled", 30),
                         moved(7, "in_progress", 1, fixed=5), moved(8, "reported", 2, filed=2, severity="critical")])
    assert ids(got["open.to_verify"]) == [1, 2], "however long ago it was fixed"
    assert ids(got["changes.fixed"]) == [1, 3], "7 was reopened"
    assert ids(got["changes.verified"]) == [3, 4]
    assert ids(got["changes.closed"]) == [5]
    assert got["changes.filed"]["text"] == "1 fault was filed (1 critical) in the last 12 h."
    assert "changes.none" not in got


def test_reports_and_alerts():
    got = lines(reports=[report(1, 1), report(2, 2, "pending_review", True), report(3, 30, "machine_draft")],
                alerts=[{"id": "alr_1", "alert_type": "roadblock"}, {"id": "alr_2", "alert_type": "roadblock"},
                        {"id": "alr_3", "alert_type": "flooding"}], done=[{"id": "wo_1", "faults": ["flt_1", "flt_2"]}])
    assert got["changes.reports"]["text"] == "2 reports were received, 1 of them urgent, in the last 12 h."
    assert ids(got["changes.reports"]) == [2, 1], "urgent first"
    assert got["reports.unconfirmed"]["text"] == "2 reports are not confirmed by the scouter yet, 1 of them urgent; the oldest came in 30 h ago."
    assert [got[f"alerts.{k}"]["text"] for k in ("roadblock", "flooding")] == ["2 roadblocks are in force.", "1 flooding alert is in force."]
    assert got["alerts.flooding"]["refs"] == [{"kind": "crew_alert", "id": "alr_3"}]
    assert (got["changes.orders_done"]["count"], len(got["changes.orders_done"]["refs"])) == (1, 2)


def test_restore_times_due_soon_name_the_first():
    a = on_order(1, 90, 60, 5, etr=NOW + timedelta(minutes=50))
    b = on_order(2, 90, 60, 5, work_order_id="wo_2", crew_id="crw_2", crew_name="Line 2", etr=NOW + timedelta(minutes=20))
    c = on_order(3, 90, 60, 5, work_order_id="wo_3", etr=NOW + timedelta(hours=5))
    got = lines([a, b, c])
    assert got["crews.etr_due"]["text"] == "2 restore times fall due in the next 4 h; the first in 20 min (Line 2)."
    assert ids(got["crews.etr_due"]) == [2, 1]
    assert got["crews.working"]["text"] == "2 crews are on 3 open work orders."


def test_a_long_line_names_the_worst_and_says_how_many_more():
    got = lines([fault(n, severity="low") for n in range(REFS + 5)])["open.total"]
    assert (got["count"], len(got["refs"]), got["more"]) == (REFS + 5, REFS, 5)


# ---- the API ----------------------------------------------------------------------------------------------------


@pytest.fixture(scope="module")
def world(client, pg):
    slug = f"org-sit-{uuid.uuid4().hex[:8]}"
    ORG_CLAIMS["SIT"] = {slug: {"id": f"kc-{slug}"}}
    org = admin.seed_org(slug, "Org S", f"kc-{slug}", url=pg["migrate"])
    admin.require_dpop(slug, False, url=pg["migrate"])
    set_tenant(slug, pg["migrate"], {"after_photo_required": False})
    boss, hand = Caller(client, org="SIT", roles=("supervisor",)), Caller(client, org="SIT")
    for c in (boss, hand):
        assert client.get("/api/v1/config", headers=c.read).status_code == 200
    yield {"org": org, "boss": boss, "hand": hand}
    del ORG_CLAIMS["SIT"]


def get(client, who, **params) -> dict:
    r = client.get("/api/v1/digest", headers=who.read, params=params)
    assert r.status_code == 200, r.text
    return {**r.json(), "by": {x["key"]: x for x in r.json()["lines"]}}


def file(client, who, at=(-87.0, 41.0), severity="high") -> str:
    r = client.post("/api/v1/hazard-flags", headers=who.read, json={
        "hazard_type": "tree_on_line", "severity": severity, "confirm_new": True,
        "point": {"type": "Point", "coordinates": list(at)}})
    assert r.status_code == 201, r.text
    return r.json()["id"]


def test_the_digest_follows_the_records_of_one_storm(client, world, superuser):
    boss, hand = world["boss"], world["hand"]
    a, b = (client.post("/api/v1/storm-events", headers=boss.read, json={"name": n}).json()["id"] for n in ("A", "B"))
    one, two, other = file(client, boss), file(client, boss, (-88.0, 41.0), "critical"), file(client, boss, (-89.0, 41.0))
    for fid, storm in ((one, a), (two, a), (other, b)):
        superuser.execute("UPDATE app.hazard_flag SET storm_event_id = %s WHERE id = %s", (storm, fid))
    d = get(client, boss, storm_event_id=a)
    assert d["by"]["open.total"]["text"] == "2 faults are open: 1 critical, 1 high."
    assert [r["id"] for r in d["by"]["open.total"]["refs"]] == [two, one]
    assert d["by"]["changes.filed"]["count"] == 2 and d["truncated"] is False

    superuser.execute("UPDATE app.hazard_flag SET created_at = now() - interval '5 hours' WHERE id = %s", (one,))
    assert get(client, boss, storm_event_id=a, hours=3)["by"]["changes.filed"]["count"] == 1
    r = client.get(f"/api/v1/hazard-flags/{one}", headers=boss.read)
    for to in ("in_progress", "remediated"):
        superuser.execute("UPDATE app.hazard_flag SET status = 'assigned' WHERE id = %s AND status = 'reported'", (one,))
        r = client.post(f"/api/v1/hazard-flags/{one}/transitions", headers={**hand.read, "If-Match": r.headers["etag"]}, json={"to": to})
        assert r.status_code == 200, r.text
    d = get(client, boss, storm_event_id=a, hours=3)
    assert [r["id"] for r in d["by"]["changes.fixed"]["refs"]] == [one] == [r["id"] for r in d["by"]["open.to_verify"]["refs"]]
    assert d["by"]["open.total"]["count"] == 1
    assert get(client, boss)["by"]["open.total"]["count"] == 2, "every storm"

    r = client.post("/api/v1/crew-alerts", headers=hand.read, json={"alert_type": "flooding", "point": {"type": "Point", "coordinates": [-87.0, 41.0]}})
    assert r.status_code == 201, r.text
    assert get(client, boss, storm_event_id=a)["by"]["alerts.flooding"]["refs"] == [{"kind": "crew_alert", "id": r.json()["id"]}]


def test_reports_are_the_storms_and_count_until_confirmed(client, world, superuser):
    boss = world["boss"]
    storm = client.post("/api/v1/storm-events", headers=boss.read, json={"name": "C"}).json()["id"]
    uid = superuser.execute("SELECT id FROM app.app_user WHERE org_id = %s LIMIT 1", (world["org"],)).fetchone()[0]
    superuser.execute("UPDATE app.storm_event SET started_at = now() - interval '2 days' WHERE id = %s", (storm,))
    superuser.execute("SET session_replication_role = replica")
    for hours, state in ((1, "pending_review"), (30, "machine_draft"), (30, "confirmed"), (90, "pending_review")):
        superuser.execute("INSERT INTO app.report (org_id, session_id, user_id, report_type, severity, review_state, body, created_at) "
                          "VALUES (%s, %s, %s, 'x', 'low', %s, '{}', now() - make_interval(hours => %s))",
                          (world["org"], uuid.uuid4().hex, uid, state, hours))
    superuser.execute("SET session_replication_role = origin")
    d = get(client, boss, storm_event_id=storm)
    assert (d["by"]["reports.unconfirmed"]["count"], d["by"]["changes.reports"]["count"]) == (2, 1)


def test_a_territory_narrows_it_and_only_the_console_roles_of_the_org_read_it(client, world, superuser, pg):
    boss = world["boss"]
    file(client, boss, (-100.0, 41.0))
    with psycopg.connect(pg["super"], autocommit=True) as su:
        ter = su.execute("INSERT INTO app.territory (org_id, name, geom) VALUES (%s, 'West', ST_Multi(ST_MakeEnvelope(-101, 40, -99, 42, 4326))::geography) "
                         "RETURNING id", (world["org"],)).fetchone()[0]
    d = get(client, boss, territory_id=ter)
    assert d["by"]["open.total"]["count"] == 1 and "reports.unconfirmed" not in d["by"], "a report with no place is in no territory"
    assert client.get("/api/v1/digest", headers=world["hand"].read).status_code == 403
    storm = client.post("/api/v1/storm-events", headers=boss.read, json={"name": "D"}).json()["id"]
    r = client.get("/api/v1/digest", headers=Caller(client, org="B", roles=("supervisor",)).read, params={"storm_event_id": storm})
    assert r.status_code == 404
