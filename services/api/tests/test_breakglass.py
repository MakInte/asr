"""Break-glass (plan 5.5, SRV-SEC-6): a user asks for a role for a while, a second admin who signed in
recently approves it, every use is an audit event, and it ends on time or when revoked. All data synthetic."""

from __future__ import annotations

import asyncio
import time
import uuid

import pytest
from fastapi.testclient import TestClient

from fieldvoice_api import admin, breakglass
from fieldvoice_api.auth import StaticKeySource
from fieldvoice_api.db import Database
from fieldvoice_api.main import create_app

from .conftest import ORG_CLAIMS, Caller, jwks, make_settings, mint


@pytest.fixture(scope="module")
def org_b(pg):
    """An org of its own, so the lists and audit events here are only this module's."""
    slug = f"org-bg-{uuid.uuid4().hex[:8]}"
    ORG_CLAIMS["BG"] = {slug: {"id": f"kc-{slug}"}}
    org = admin.seed_org(slug, "Org BG", f"kc-{slug}", url=pg["migrate"])
    admin.require_dpop(slug, False, url=pg["migrate"])
    yield org
    del ORG_CLAIMS["BG"]


@pytest.fixture(scope="module")
def bclient(pg, store, pushes, org_b):
    app = create_app(make_settings(pg), store=store, keys=StaticKeySource(jwks()), push=pushes)
    with TestClient(app) as c:
        yield c


def fresh(c: Caller, roles=("admin",), age: int = 0) -> dict:
    """The caller's read token with a sign-in `age` seconds ago (RFC 9470 `auth_time`)."""
    return {"Authorization": f"Bearer {mint(c.sub, c.org, 'openid read', roles, auth_time=int(time.time()) - age)}"}


def ask(c: Caller, role="admin", minutes=15, reason="storm night, the admin is unreachable"):
    return c.client.post("/api/v1/break-glass", headers=c.read, json={"role": role, "reason": reason,
                                                                    "minutes": minutes})


def decide(c: Caller, gid: str, approve=True, headers=None, note=None):
    return c.client.post(f"/api/v1/break-glass/{gid}/decision", headers=headers or fresh(c),
                         json={"approve": approve, "note": note})


def err(r) -> tuple[int, str]:
    return r.status_code, r.json()["code"]


def events(superuser, gid: str) -> list[tuple[str, dict]]:
    return superuser.execute("SELECT action, detail FROM app.audit_event WHERE subject = %s ORDER BY seq",
                             (gid,)).fetchall()


def test_a_second_admin_approves_and_every_use_is_flagged(bclient, superuser):
    worker, boss = Caller(bclient, org="BG"), Caller(bclient, org="BG", roles=("admin",))
    assert err(bclient.get("/api/v1/retention", headers=worker.read)) == (403, "forbidden")

    r = ask(worker)
    assert r.status_code == 201, r.text
    g = r.json()
    assert (g["state"], g["role"], g["minutes"], g["expires_at"]) == ("pending", "admin", 15, None)
    assert r.headers["cache-control"] == "no-store"
    assert err(ask(worker)) == (409, "break_glass_open")      # one open request at a time
    assert err(ask(boss)) == (409, "has_role")
    assert err(bclient.get("/api/v1/retention", headers=worker.read)) == (403, "forbidden")  # not yet

    # The requester sees their own; admins see everyone's.
    mine = bclient.get("/api/v1/break-glass", headers=worker.read).json()["grants"]
    assert [x["id"] for x in mine] == [g["id"]]
    assert g["id"] in [x["id"] for x in bclient.get("/api/v1/break-glass?state=pending",
                                                    headers=boss.read).json()["grants"]]
    assert bclient.get("/api/v1/break-glass?state=active", headers=boss.read).json()["grants"] == []

    # Deciding needs the admin role, a recent sign-in, and someone other than the requester.
    assert err(decide(worker, g["id"], headers=fresh(worker, ("field_worker",)))) == (403, "forbidden")
    r = decide(boss, g["id"], headers=boss.read)                      # no auth_time
    assert err(r) == (401, "step_up_required")
    assert 'error="insufficient_user_authentication"' in r.headers["www-authenticate"]
    assert "max_age=300" in r.headers["www-authenticate"]
    assert err(decide(boss, g["id"], headers=fresh(boss, age=3600))) == (401, "step_up_required")
    r = decide(boss, g["id"], note="ok for tonight")
    assert r.status_code == 200, r.text
    g = r.json()
    assert (g["state"], g["decision_note"]) == ("active", "ok for tonight") and g["expires_at"]
    assert err(decide(boss, g["id"])) == (409, "not_pending")

    # The grant works where the permission table decides, and each use is an audit event.
    r = bclient.get("/api/v1/retention", headers=worker.read)
    assert r.status_code == 200, r.text
    used = [d for a, d in events(superuser, g["id"]) if a == "break_glass.used"]
    assert used and used[-1]["role"] == "admin" and used[-1]["action"] == "retention.read"
    assert used[-1]["path"] == "/api/v1/retention"

    # A grant can't decide grants or change retention, even with a fresh sign-in.
    other = Caller(bclient, org="BG")
    pending = ask(other, role="auditor").json()
    assert err(decide(worker, pending["id"], headers=fresh(worker, ("field_worker",)))) == (403, "break_glass_refused")
    r = bclient.put("/api/v1/retention/audio", headers=fresh(worker, ("field_worker",)), json={"days": 30})
    assert err(r) == (403, "break_glass_refused")

    # Another user can't end it, or see it; the holder can.
    assert err(bclient.post(f"/api/v1/break-glass/{g['id']}/revocation", headers=other.read)) == (404, "not_found")
    r = bclient.post(f"/api/v1/break-glass/{g['id']}/revocation", headers=worker.read)
    assert r.status_code == 200, r.text
    assert r.json()["state"] == "revoked" and r.json()["revoked_by"] == r.json()["requested_by"]
    assert err(bclient.post(f"/api/v1/break-glass/{g['id']}/revocation", headers=worker.read)) == (409, "not_active")
    assert err(bclient.get("/api/v1/retention", headers=worker.read)) == (403, "forbidden")

    actions = [a for a, _ in events(superuser, g["id"])]
    assert actions[:2] == ["break_glass.requested", "break_glass.approved"]
    assert actions[-1] == "break_glass.revoked" and "break_glass.used" in actions


def test_a_denied_request_grants_nothing_and_an_admin_can_end_a_grant(bclient, superuser):
    worker, boss = Caller(bclient, org="BG", roles=("supervisor",)), Caller(bclient, org="BG", roles=("admin",))
    g = ask(worker, role="auditor").json()
    r = decide(boss, g["id"], approve=False, note="ask the duty auditor")
    assert r.status_code == 200 and r.json()["state"] == "denied" and r.json()["expires_at"] is None
    assert err(bclient.get("/api/v1/retention", headers=worker.read)) == (403, "forbidden")
    assert err(bclient.post(f"/api/v1/break-glass/{g['id']}/revocation", headers=worker.read)) == (409, "not_active")

    g = ask(worker, role="auditor").json()                     # denied isn't open: a new request is fine
    assert decide(boss, g["id"]).status_code == 200
    assert bclient.get("/api/v1/retention", headers=worker.read).status_code == 200
    r = bclient.post(f"/api/v1/break-glass/{g['id']}/revocation", headers=boss.read)
    assert r.status_code == 200 and r.json()["state"] == "revoked"
    assert err(bclient.get("/api/v1/retention", headers=worker.read)) == (403, "forbidden")


def test_bad_requests(bclient):
    worker = Caller(bclient, org="BG")
    assert ask(worker, reason="short").status_code == 422
    assert ask(worker, minutes=241).status_code == 422
    assert ask(worker, role="root").status_code == 422
    assert bclient.get("/api/v1/break-glass?state=nope", headers=worker.read).status_code == 400
    assert bclient.post("/api/v1/break-glass/bg_nope/revocation", headers=worker.read).status_code == 400
    boss = Caller(bclient, org="BG", roles=("admin",))
    assert err(decide(boss, "bg_" + "0" * 20)) == (404, "not_found")


def close(pg, org_id) -> int:
    async def go():
        db = Database(pg["app"])
        await db.open()
        try:
            async with db.tx(org_id) as conn:
                return await breakglass.close_lapsed(conn, org_id)
        finally:
            await db.close()

    return asyncio.run(go())


def test_grants_run_out_and_undecided_requests_lapse_each_noted_once(bclient, pg, org_b, superuser):
    worker, boss = Caller(bclient, org="BG"), Caller(bclient, org="BG", roles=("admin",))
    close(pg, org_b)                                            # whatever earlier tests left
    g = ask(worker, minutes=5).json()
    assert decide(boss, g["id"]).status_code == 200
    assert bclient.get("/api/v1/retention", headers=worker.read).status_code == 200
    superuser.execute("""UPDATE app.break_glass SET requested_at = now() - interval '1 hour',
                                decided_at = now() - interval '50 minutes', expires_at = now() - interval '1 minute'
                         WHERE id = %s""", (g["id"],))
    assert err(bclient.get("/api/v1/retention", headers=worker.read)) == (403, "forbidden")
    assert bclient.get("/api/v1/break-glass", headers=worker.read).json()["grants"][0]["state"] == "expired"

    late = ask(worker).json()                                   # expired isn't open either
    superuser.execute("UPDATE app.break_glass SET requested_at = now() - interval '61 minutes' WHERE id = %s",
                      (late["id"],))
    assert err(decide(boss, late["id"])) == (409, "not_pending")
    assert close(pg, org_b) == 2
    assert close(pg, org_b) == 0
    assert [a for a, _ in events(superuser, g["id"])][-1] == "break_glass.expired"
    assert [a for a, _ in events(superuser, late["id"])][-1] == "break_glass.lapsed"


def dashboard_events(superuser, org_id) -> list[tuple[str, bool]]:
    return superuser.execute("""SELECT type, high FROM app.event WHERE org_id = %s AND audience = 'dashboard'
                                AND type = 'break_glass' ORDER BY seq""", (org_id,)).fetchall()


def test_every_change_tells_the_consoles(bclient, pg, org_b, superuser):
    """T7.35 B4: a request is a high-priority dashboard event; a decision, revocation or lapse is an ordinary one.
    None names the grant: the console fetches the list."""
    worker, boss = Caller(bclient, org="BG"), Caller(bclient, org="BG", roles=("admin",))
    close(pg, org_b)
    before = len(dashboard_events(superuser, org_b))
    g = ask(worker, role="auditor").json()
    assert dashboard_events(superuser, org_b)[before:] == [("break_glass", True)]
    assert decide(boss, g["id"]).status_code == 200
    assert bclient.post(f"/api/v1/break-glass/{g['id']}/revocation", headers=boss.read).status_code == 200
    assert dashboard_events(superuser, org_b)[before + 1:] == [("break_glass", False)] * 2

    late = ask(worker, role="auditor").json()
    superuser.execute("UPDATE app.break_glass SET requested_at = now() - interval '61 minutes' WHERE id = %s",
                      (late["id"],))
    n = len(dashboard_events(superuser, org_b))
    assert close(pg, org_b) == 1
    assert len(dashboard_events(superuser, org_b)) == n + 1    # one event however many lapse
    assert close(pg, org_b) == 0
    assert len(dashboard_events(superuser, org_b)) == n + 1    # nothing lapsed, nothing said


def test_the_dispatcher_role_can_be_asked_for(bclient):
    """T7.35: migration 0038 widened the stored role list with the new role."""
    worker, boss = Caller(bclient, org="BG"), Caller(bclient, org="BG", roles=("admin",))
    g = ask(worker, role="dispatcher").json()
    assert g["role"] == "dispatcher"
    assert decide(boss, g["id"]).status_code == 200
    assert bclient.get("/api/v1/queue", headers=worker.read).status_code == 200      # triage.read
    assert bclient.post(f"/api/v1/break-glass/{g['id']}/revocation", headers=worker.read).status_code == 200
