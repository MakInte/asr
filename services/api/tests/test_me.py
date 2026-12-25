"""`GET /me` (Rscribe plan T7.35 B2, FUR §9 B2): who the caller is and what they may do."""

from __future__ import annotations

import time
import uuid
from datetime import datetime, timedelta, timezone

import yaml
from jsonschema import Draft202012Validator

from fieldvoice_api import admin
from fieldvoice_api.access import NOT_BY_BREAK_GLASS, PERMISSIONS, allows

from .conftest import SCHEMAS, Caller, DpopCaller, mint
from .test_access import square
from .test_webkeys import Browser

ME = yaml.safe_load((SCHEMAS / "openapi.yaml").read_text())["components"]["schemas"]["Me"]


def me(client, headers: dict) -> dict:
    r = client.get("/api/v1/me", headers=headers)
    assert r.status_code == 200, r.text
    assert r.headers["cache-control"] == "no-store"
    Draft202012Validator(ME).validate(r.json())
    return r.json()


def test_a_field_worker_sees_their_own_permissions(client):
    c = Caller(client)
    body = me(client, c.read)
    assert body["org"]["slug"] == "org-a" and body["user"]["display_name"] == c.sub
    assert body["roles"] == ["field_worker"] and body["break_glass"] == [] and body["break_glass_permissions"] == []
    assert body["permissions"] == sorted(a for a in PERMISSIONS if allows(("field_worker",), a))
    assert "fault.file" in body["permissions"] and "fault.move.assigned" not in body["permissions"]
    assert (body["territories"], body["access_expires_at"], body["work_functions"]) == (None, None, [])
    assert (body["credential"], body["web_key_id"], body["signed_in_at"]) == ("bearer", None, None)


def test_every_role_gets_what_the_permission_table_says(client):
    for role in ("dispatcher", "supervisor", "admin", "auditor"):
        c = Caller(client, roles=(role,))
        assert me(client, c.read)["permissions"] == sorted(a for a in PERMISSIONS if allows((role,), a)), role


def test_territories_and_a_guests_end_of_access(client, pg):
    c = Caller(client)
    me(client, c.read)   # signs in once, so the user row exists
    tag = uuid.uuid4().hex[:6]
    ter = admin.add_territory("org-a", f"Me test {tag}", square(-90.0, 40.0), url=pg["migrate"])
    ends = (datetime.now(timezone.utc) + timedelta(days=2)).replace(microsecond=0)
    admin.set_access("org-a", c.sub, [], [ter], expires_at=ends.isoformat(), url=pg["migrate"])
    body = me(client, c.read)
    assert body["territories"] == [{"id": ter, "name": f"Me test {tag}"}]
    assert datetime.fromisoformat(body["access_expires_at"]) == ends


def test_a_live_break_glass_grant_adds_permissions_but_never_governance(client):
    worker, boss = Caller(client), Caller(client, roles=("admin",))
    r = client.post("/api/v1/break-glass", headers=worker.read,
                    json={"role": "admin", "reason": "storm night, the admin is unreachable", "minutes": 15})
    assert r.status_code == 201, r.text
    gid = r.json()["id"]
    fresh = {"Authorization": f"Bearer {mint(boss.sub, 'A', 'openid read', ('admin',), auth_time=int(time.time()))}"}
    assert client.post(f"/api/v1/break-glass/{gid}/decision", headers=fresh, json={"approve": True}).status_code == 200
    body = me(client, worker.read)
    assert [(g["id"], g["role"]) for g in body["break_glass"]] == [(gid, "admin")]
    assert "access.manage" in body["break_glass_permissions"] and "fault.move.assigned" in body["break_glass_permissions"]
    assert not NOT_BY_BREAK_GLASS & set(body["break_glass_permissions"])
    assert not set(body["permissions"]) & set(body["break_glass_permissions"])
    assert "access.manage" not in body["permissions"]   # own permissions stay the role's


def test_a_browser_is_told_it_signed_with_its_web_key(client):
    b = Browser(client)
    kid = b.register().json()["id"]
    r = b.call("GET", "/api/v1/me")
    assert r.status_code == 200, r.text
    assert (r.json()["credential"], r.json()["web_key_id"]) == ("web_key", kid)
    assert isinstance(r.json()["signed_in_at"], int)


def test_a_phone_is_told_it_signed_with_its_device_key(client):
    c = DpopCaller(client)
    c.enrol()
    r = c.call("GET", "/api/v1/me")
    assert (r.status_code, r.json()["credential"], r.json()["web_key_id"]) == (200, "device", None)
