"""Closeout sign-offs and the Safe to Re-Energize gate (plan 3.5), in org-h (shared with test_photos, whose
tenant_config fixture this reuses). All synthetic."""

from __future__ import annotations

from .conftest import REENERGIZE_ANSWERS, Caller, photo_put, sign_reenergize
from .test_photos import fault, move, org_h, spot, tenant_config  # noqa: F401 - fixtures

__all__ = ["org_h", "tenant_config"]


def fixed(c: Caller, boss: Caller, where) -> dict:
    """A fault, fixed by [c] with an after photo, ready to verify."""
    flag = fault(c, where)
    assert photo_put(c, c.enrol(), flag_id=flag["id"], where=where).status_code == 201
    r = move(c, flag, "remediated")
    assert r.status_code == 200, r.text
    return r.json()


def test_a_complete_checklist_is_signed_with_name_time_and_place(client, org_h):
    c = Caller(client, org="H")
    where = spot()
    flag = fault(c, where)
    r = sign_reenergize(c, flag["id"], where=where)
    assert r.status_code == 201, r.text
    s = r.json()
    assert (s["signer_name"], s["point"]["coordinates"], s["kind"]) == ("Pat Lineworker", list(where),
                                                                         "safe_to_reenergize")
    assert s["signed_at"] and s["template_version"] >= 1 and s["superseded_by"] is None
    assert client.get(f"/api/v1/sign-offs/{s['id']}", headers=c.read).json() == s
    assert [x["id"] for x in client.get("/api/v1/sign-offs", headers=c.read,
                                        params={"flag_id": flag["id"]}).json()["sign_offs"]] == [s["id"]]


def test_an_incomplete_checklist_is_refused_item_by_item(client, org_h):
    c = Caller(client, org="H")
    where = spot()
    flag, other = fault(c, where), fault(c, spot())
    bad = {**REENERGIZE_ANSWERS, "grounds_count": 50, "device": "Fuse holder", "extra": 1}
    del bad["crew_clear"]
    r = sign_reenergize(c, flag["id"], answers=bad)
    assert (r.status_code, r.json()["code"]) == (422, "checklist_incomplete")
    assert sorted(e["pointer"] for e in r.json()["errors"]) == [
        "/answers/crew_clear", "/answers/device", "/answers/extra", "/answers/grounds_count"]
    r = sign_reenergize(c, flag["id"], answers={**REENERGIZE_ANSWERS, "grounds_removed": False})
    assert r.json()["errors"][0]["pointer"] == "/answers/grounds_removed", "a check must be ticked"
    elsewhere = photo_put(c, c.enrol(), flag_id=other["id"]).json()
    r = sign_reenergize(c, flag["id"], answers={**REENERGIZE_ANSWERS, "after_photo": elsewhere["id"]})
    assert r.json()["errors"][0]["pointer"] == "/answers/after_photo", "a photo of another fault"
    here = photo_put(c, c.enrol(), flag_id=flag["id"], where=where).json()
    assert sign_reenergize(c, flag["id"], answers={**REENERGIZE_ANSWERS, "after_photo": here["id"]}).status_code == 201
    r = sign_reenergize(c, flag["id"], template_code="no_such_list")
    assert r.json()["code"] == "unknown_template"
    assert sign_reenergize(c).json()["code"] == "unlinked_sign_off"


def test_sign_offs_are_never_changed_and_a_correction_supersedes(client, org_h, superuser):
    c = Caller(client, org="H")
    flag = fault(c, spot())
    first = sign_reenergize(c, flag["id"]).json()
    assert not superuser.execute("SELECT has_table_privilege('fv_app', 'app.sign_off', 'UPDATE') "
                                 "OR has_table_privilege('fv_app', 'app.sign_off', 'DELETE')").fetchone()[0]
    fix = sign_reenergize(c, flag["id"], supersedes=first["id"], answers={**REENERGIZE_ANSWERS, "grounds_count": 3})
    assert fix.status_code == 201 and fix.json()["supersedes"] == first["id"]
    assert client.get(f"/api/v1/sign-offs/{first['id']}", headers=c.read).json()["superseded_by"] == fix.json()["id"]
    r = sign_reenergize(c, flag["id"], supersedes=first["id"])
    assert (r.status_code, r.json()["code"]) == (409, "already_superseded")
    r = sign_reenergize(c, fault(c, spot())["id"], supersedes=fix.json()["id"])
    assert r.json()["code"] == "unknown_sign_off", "a correction is for the same fault"
    assert client.get(f"/api/v1/sign-offs/{first['id']}", headers=c.read).json()["answers"]["grounds_count"] == 2


def test_verified_needs_the_checklist_for_the_fault_or_its_work_order(client, org_h):
    boss, crew_worker, outsider = (Caller(client, org="H", roles=("supervisor",)), Caller(client, org="H"),
                                   Caller(client, org="H"))
    where = spot()
    flag = fixed(crew_worker, boss, where)
    r = move(boss, flag, "verified")
    assert (r.status_code, r.json()["code"]) == (409, "checklist_required")

    assert client.get("/api/v1/config", headers=crew_worker.read).status_code == 200
    users = {u["display_name"]: u["id"] for u in client.get("/api/v1/users", headers=boss.read).json()["users"]}
    crew = client.post("/api/v1/crews", headers=boss.read, json={"name": "Line 9"}).json()
    assert client.put(f"/api/v1/crews/{crew['id']}/members/{users[crew_worker.sub]}", headers=boss.read,
                      json={}).status_code == 200
    wo = client.post("/api/v1/work-orders", headers=boss.read,
                     json={"flag_ids": [flag["id"]], "crew_id": crew["id"]}).json()
    r = sign_reenergize(outsider, work_order_id=wo["id"])
    assert (r.status_code, r.json()["code"]) == (422, "unknown_work_order"), "not their crew's"
    assert sign_reenergize(crew_worker, work_order_id=wo["id"], where=where).status_code == 201
    r = move(boss, flag, "verified")
    assert r.status_code == 200 and r.json()["status"] == "verified"


def test_the_org_can_turn_the_gate_off(client, org_h, tenant_config):
    boss, c = Caller(client, org="H", roles=("supervisor",)), Caller(client, org="H")
    flag = fixed(c, boss, spot())
    tenant_config({"reenergize_checklist_required": False})
    try:
        assert move(boss, flag, "verified").status_code == 200
    finally:
        tenant_config({"after_photo_required": True})
