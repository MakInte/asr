"""The access model (plan phase 0.5, access.py, migration 0018): role × work function × territory.

Table-driven over the four roles and three territory scopes (unrestricted, the territory the object is in,
another territory) on HazardFlag (read, list, move) and Report (revise someone else's).
"""

from __future__ import annotations

import uuid

import pytest

from fieldvoice_api import access, admin
from fieldvoice_api.access import PERMISSIONS, allows

from .conftest import Caller
from .test_reports import fixture, stub_report

CHICAGO = (-87.6298, 41.8781)  # the hazard-pin fixture's point
ROLES = ("field_worker", "dispatcher", "supervisor", "admin", "auditor")
SCOPES = ("unrestricted", "home", "away")


def square(lon: float, lat: float, d: float = 0.5) -> dict:
    return {"type": "Polygon", "coordinates": [[[lon - d, lat - d], [lon + d, lat - d], [lon + d, lat + d],
                                                [lon - d, lat + d], [lon - d, lat - d]]]}


@pytest.fixture(scope="module")
def territories(pg):
    tag = uuid.uuid4().hex[:6]
    return {"home": admin.add_territory("org-a", f"Chicago {tag}", square(*CHICAGO), url=pg["migrate"]),
            "away": admin.add_territory("org-a", f"Amarillo {tag}", square(-101.8, 35.2), url=pg["migrate"])}


def person(client, role: str, scope: str, territories, pg) -> Caller:
    c = Caller(client, roles=(role,))
    c.enrol()  # signs in once, so the user row exists
    if scope != "unrestricted":
        admin.set_access("org-a", c.sub, [], [territories[scope]], url=pg["migrate"])
    return c


def file_fault(client, lon: float, lat: float) -> dict:
    boss = Caller(client, roles=("admin",))
    r = client.post("/api/v1/hazard-flags", headers=boss.read,
                    json={"hazard_type": "pole_down", "severity": "high", "confirm_new": True,
                          "point": {"type": "Point", "coordinates": [lon, lat]}})
    assert r.status_code == 201, r.text
    return r.json()


MATRIX = [(role, scope) for role in ROLES for scope in SCOPES]


@pytest.mark.parametrize(("role", "scope"), MATRIX)
def test_reading_a_fault(client, pg, territories, role, scope):
    flag = file_fault(client, *CHICAGO)
    c = person(client, role, scope, territories, pg)
    visible = scope != "away"
    r = client.get(f"/api/v1/hazard-flags/{flag['id']}", headers=c.read)
    assert r.status_code == (200 if visible else 404), r.text
    near = client.get("/api/v1/hazard-flags", headers=c.read,
                      params={"lon": CHICAGO[0], "lat": CHICAGO[1], "radius_m": 100}).json()["flags"]
    assert (flag["id"] in {f["id"] for f in near}) is visible


MOVE_TO = "in_progress"  # field workers, supervisors and admins may; auditors may not


@pytest.mark.parametrize(("role", "scope"), MATRIX)
def test_moving_a_fault(client, pg, territories, role, scope):
    flag = file_fault(client, *CHICAGO)
    c = person(client, role, scope, territories, pg)
    r = client.post(f"/api/v1/hazard-flags/{flag['id']}/transitions", headers={**c.read, "If-Match": '"1"'},
                    json={"to": MOVE_TO})
    if scope == "away":
        expected = 404  # invisible: not even a 403 that says it exists
    else:
        expected = 200 if allows((role,), f"fault.move.{MOVE_TO}") else 403
    assert r.status_code == expected, r.text


@pytest.mark.parametrize(("role", "scope"), MATRIX)
def test_revising_someone_elses_report(stub_client, pg, territories, role, scope):
    author = Caller(stub_client)
    _, report = stub_report(author, "hazard-pin")
    c = person(stub_client, role, scope, territories, pg)
    r = stub_client.post(f"/api/v1/reports/{report['id']}/revisions",
                         headers={**c.read, "If-Match": f'"{report["version"]}"'},
                         json={"reason": "worker_edit", "ops": [{"op": "set_severity", "severity": "high"}]})
    if scope == "away" or role == "field_worker":
        expected = {404}  # outside the territory, or another worker's report: invisible
    elif allows((role,), "report.revise_others"):
        expected = {202}
    else:
        expected = {403}
    assert r.status_code in expected, r.text


def test_the_author_and_their_own_faults_stay_visible_outside_their_territory(client, pg, territories):
    guest = person(client, "field_worker", "away", territories, pg)
    r = client.post("/api/v1/hazard-flags", headers=guest.read,
                    json={"hazard_type": "tree_on_line", "severity": "low", "confirm_new": True,
                          "point": {"type": "Point", "coordinates": list(CHICAGO)}})
    assert r.status_code == 201, r.text  # a mutual-aid crew may report what it finds anywhere
    assert client.get(f"/api/v1/hazard-flags/{r.json()['id']}", headers=guest.read).status_code == 200


def test_an_expired_assignment_is_refused(client, pg, territories):
    c = person(client, "supervisor", "unrestricted", territories, pg)
    admin.set_access("org-a", c.sub, [], None, "2020-01-01T00:00:00Z", url=pg["migrate"])
    flag = file_fault(client, *CHICAGO)
    r = client.post(f"/api/v1/hazard-flags/{flag['id']}/transitions", headers={**c.read, "If-Match": '"1"'},
                    json={"to": "assigned"})
    assert r.status_code == 403 and r.json()["code"] == "access_expired"


def test_a_rule_can_require_a_work_function(monkeypatch):
    monkeypatch.setitem(PERMISSIONS, "fault.move.remediated",
                        access.Rule(access.OPERATORS, frozenset({"line"})))
    assert not allows(("field_worker",), "fault.move.remediated")
    assert not allows(("field_worker",), "fault.move.remediated", frozenset({"vegetation"}))
    assert allows(("field_worker",), "fault.move.remediated", frozenset({"line", "vegetation"}))
    assert not allows(("auditor",), "fault.move.remediated", frozenset({"line"}))
    assert not allows(("admin",), "no.such.action")


def test_work_functions_and_territories_are_checked_when_assigned(client, pg, territories):
    admin.add_work_function("org-a", "line", "Line crew", url=pg["migrate"])
    c = person(client, "field_worker", "unrestricted", territories, pg)
    with pytest.raises(SystemExit, match="unknown work functions"):
        admin.set_access("org-a", c.sub, ["tree_trimming"], None, url=pg["migrate"])
    with pytest.raises(SystemExit, match="unknown territories"):
        admin.set_access("org-a", c.sub, ["line"], ["Atlantis"], url=pg["migrate"])
    with pytest.raises(SystemExit, match="sign in once"):
        admin.set_access("org-a", "nobody-yet", ["line"], None, url=pg["migrate"])
    assert admin.set_access("org-a", c.sub, ["line"], None, url=pg["migrate"])["work_functions"] == ["line"]


def test_the_fixture_is_where_the_matrix_expects():
    assert tuple(fixture("hazard-pin")["reports"][0]["location"]["point"]["coordinates"]) == CHICAGO


def test_the_dispatcher_watches_and_messages_but_moves_and_manages_nothing():
    """T7.35: the dispatcher role sits between field_worker and supervisor."""
    from fieldvoice_api.auth import KNOWN_ROLES, WEB_ROLES

    d = ("dispatcher",)
    for action in ("fault.read", "fault.file", "events.dashboard", "feed.read", "roster.read", "recommend.read",
                   "message.send", "triage.read", "user.read", "work_order.read_all", "web_key.register"):
        assert allows(d, action), action
    for action in ("fault.move.assigned", "fault.move.in_progress", "fault.move.verified", "work_order.manage",
                   "crew.manage", "storm.manage", "audio.play", "evidence.export", "customer_count.read",
                   "kpi.read", "audit.read", "access.manage", "break_glass.decide", "web_key.manage_all"):
        assert not allows(d, action), action
    # Everything a field worker may do, a dispatcher may too, except a field worker's own-fault cancel.
    worker = {a for a in PERMISSIONS if allows(("field_worker",), a)}
    assert worker - {a for a in PERMISSIONS if allows(d, a)} <= {
        "fault.move.in_progress", "fault.move.remediated", "fault.move.duplicate", "fault.cancel_own_reported",
        "crew_alert.create", "crew_alert.clear", "transcript.correct", "photo.upload", "sign_off.create",
        "work_order.progress"}
    # And a supervisor may do everything a dispatcher may.
    assert all(allows(("supervisor",), a) for a in PERMISSIONS if allows(d, a))
    # The new Rscribe actions: who exactly.
    assert {r for r in KNOWN_ROLES if allows((r,), "message.send")} == {"dispatcher", "supervisor"}
    assert {r for r in KNOWN_ROLES if allows((r,), "roster.read")} == {"dispatcher", "supervisor", "admin"}
    assert {r for r in KNOWN_ROLES if allows((r,), "recommend.read")} == {"dispatcher", "supervisor", "admin"}
    assert {r for r in KNOWN_ROLES if allows((r,), "feed.read")} == WEB_ROLES
    # Whoever may register a console key is a console role, and the other way round.
    assert {r for r in KNOWN_ROLES if allows((r,), "web_key.register")} == WEB_ROLES


def test_a_dispatcher_reads_the_queue_and_the_people(client):
    """The fault moves are in the matrix above (ROLES has the dispatcher); these are the console reads."""
    d = Caller(client, roles=("dispatcher",))
    assert client.get("/api/v1/queue", headers=d.read).status_code == 200
    assert client.get("/api/v1/users", headers=d.read).status_code == 200
    assert client.get("/api/v1/retention", headers=d.read).status_code == 403
