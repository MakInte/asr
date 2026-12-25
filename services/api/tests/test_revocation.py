"""Revoking a device and wiping it remotely (Rscribe T8.19, 10 §6.6; revocation.py, migration 0051)."""

from __future__ import annotations

import base64
import hashlib
import json
import time

from fieldvoice_api.signing import WIPE_ACK_TYP, WIPE_TYP, public_key_of, sign_jws, verify_jws

from .conftest import DpopCaller, DpopKey, mint, open_body, registration, ulid

API = "/api/v1"


def admin(org: str = "A", roles=("admin",), age: int | None = 0, sub: str = "admin-revoker") -> dict:
    """An admin's bearer token (org A takes bearer tokens), signed in `age` seconds ago."""
    extra = {} if age is None else {"auth_time": int(time.time()) - age}
    return {"Authorization": f"Bearer {mint(sub, org, 'openid read', roles, **extra)}"}


def code(r) -> tuple[int, str]:
    return r.status_code, r.json().get("code")


def revoke(client, device: str, headers: dict | None = None, **body):
    return client.post(f"{API}/devices/{device}/revoke", headers=headers or admin(),
                       json={"reason": "phone lost on the Maple St job", **body})


def phone(client) -> tuple[DpopCaller, str]:
    c = DpopCaller(client)
    return c, c.enrol()


def audits(superuser, action: str, subject: str) -> list[dict]:
    return [d for (d,) in superuser.execute(
        "SELECT detail FROM app.audit_event WHERE action = %s AND subject = %s ORDER BY seq", (action, subject))]


def command(r, pinned: dict) -> dict:
    """What the phone does with a refusal that carries a wipe: verify it with the receipt key it pinned."""
    body = r.json()
    _, payload = verify_jws(public_key_of(pinned["jwk"]), body["wipe"], WIPE_TYP)
    return json.loads(payload)


def ack(key: DpopKey, org_id: str, device: str, wipe_jws: str, **over) -> str:
    claims = {"cmd": "wipe_ack", "org_id": org_id, "device_id": device,
              "command_sha256": hashlib.sha256(wipe_jws.encode()).hexdigest(), "wiped_at": "2026-12-23T10:00:00Z"}
    return sign_jws(key.priv, {"typ": WIPE_ACK_TYP}, json.dumps({**claims, **over}).encode())


def test_an_admin_revokes_a_device_and_its_key_is_refused(client, superuser):
    c, device = phone(client)
    assert c.call("GET", f"{API}/me").status_code == 200
    r = revoke(client, device)
    assert r.status_code == 200, r.text
    d = r.json()
    assert (d["status"], d["revoke_reason"], d["wipe_requested_at"]) == ("revoked", "phone lost on the Maple St job", None)
    refused = c.call("GET", f"{API}/me")
    assert code(refused) == (403, "device_revoked") and "wipe" not in refused.json()
    [a] = audits(superuser, "device.revoked", device)
    assert (a["jkt"], a["reason"]) == (c.key.jkt, "phone lost on the Maple St job")
    # Revoking again changes nothing and isn't audited again.
    again = revoke(client, device, reason="again")
    assert (again.json()["revoked_at"], again.json()["revoke_reason"]) == (d["revoked_at"], d["revoke_reason"])
    assert len(audits(superuser, "device.revoked", device)) == 1


def test_only_an_admin_who_just_signed_in_revokes(client):
    _, device = phone(client)
    assert code(revoke(client, device, admin(roles=("supervisor",)))) == (403, "forbidden")
    assert code(revoke(client, device, admin(roles=("field_worker",)))) == (403, "forbidden")
    assert code(revoke(client, device, admin(age=None))) == (401, "step_up_required")
    assert code(revoke(client, device, admin(age=24 * 3600))) == (401, "step_up_required")
    assert code(client.post(f"{API}/devices/{device}/revoke", headers=admin(), json={})) == (422, "schema_invalid_fields")
    assert code(revoke(client, device, reason="")) == (422, "schema_invalid_fields")
    # Another org's admin doesn't see the device.
    assert code(revoke(client, device, admin(org="B"))) == (404, "not_found")
    assert code(revoke(client, "not-a-uuid")) == (404, "not_found")


def test_a_wipe_is_signed_by_the_pinned_key_and_rides_every_refusal(client, superuser):
    c, device = phone(client)
    r = revoke(client, device, wipe=True)
    assert r.status_code == 200, r.text
    assert r.json()["status"] == "wipe_pending" and r.json()["wipe_requested_at"]
    refused = c.call("GET", f"{API}/me")
    assert code(refused) == (403, "device_revoked")
    cmd = command(refused, c.receipt_key)
    install = superuser.execute("SELECT install_id FROM app.device WHERE id = %s", (device,)).fetchone()[0]
    assert {k: cmd[k] for k in ("cmd", "device_id", "install_id", "jkt")} == \
        {"cmd": "wipe", "device_id": device, "install_id": install, "jkt": c.key.jkt}
    assert "reason" not in cmd and refused.json()["endorsements"] == []
    # The same command every time, from any call the key makes.
    assert c.call("GET", f"{API}/storm-events").json()["wipe"] == refused.json()["wipe"]
    # Enrolling again (same install, or the same key under a new install) is refused with it too.
    same = registration(install)
    same["public_key_spki"] = base64.b64encode(c.key.spki).decode()
    for body in (same, {**registration(), "public_key_spki": same["public_key_spki"]}):
        again = c.call("POST", f"{API}/devices", json=body)
        assert code(again) == (403, "device_revoked") and again.json()["wipe"] == refused.json()["wipe"]
    [a] = audits(superuser, "device.wipe_ordered", device)
    assert a["unsent_sessions"] == [] and a["kid"] == c.receipt_key["kid"]
    # A wipe can't be ordered twice or taken back: the command stays.
    assert revoke(client, device, wipe=True).json()["wipe_requested_at"] == r.json()["wipe_requested_at"]
    assert len(audits(superuser, "device.wipe_ordered", device)) == 1


def test_a_revoked_device_can_be_wiped_later(client):
    c, device = phone(client)
    assert revoke(client, device).json()["status"] == "revoked"
    assert "wipe" not in c.call("GET", f"{API}/me").json()
    assert revoke(client, device, wipe=True).json()["status"] == "wipe_pending"
    assert command(c.call("GET", f"{API}/me"), c.receipt_key)["device_id"] == device


def test_a_wipe_that_loses_unsent_sessions_needs_their_count(client, superuser):
    c, device = phone(client)
    sid = ulid()
    assert c.call("PUT", f"{API}/sessions/{sid}", "upload",
                  json=open_body(sid, device, user_id=c.sub)).status_code == 201
    shown = client.get(f"{API}/devices/{device}", headers=admin(roles=("supervisor",))).json()
    assert (shown["unsent_sessions"], shown["unsent_session_ids"]) == (1, [sid])
    r = revoke(client, device, wipe=True)
    assert code(r) == (409, "unsent_sessions")
    assert (r.json()["unsent_sessions"], r.json()["session_ids"]) == (1, [sid])
    assert code(revoke(client, device, wipe=True, unsent_sessions=0)) == (409, "unsent_sessions")
    # A refused request changes nothing: the device isn't even revoked.
    row = superuser.execute("SELECT revoked_at, wipe_jws FROM app.device WHERE id = %s", (device,)).fetchone()
    assert row == (None, None)
    ok = revoke(client, device, wipe=True, unsent_sessions=1)
    assert ok.status_code == 200, ok.text
    assert ok.json()["sessions_lost_to_wipe"] == [sid]
    assert audits(superuser, "device.wipe_ordered", device)[0]["unsent_sessions"] == [sid]


def test_the_phone_acknowledges_the_wipe_with_its_device_key(client, superuser):
    c, device = phone(client)
    revoke(client, device, wipe=True)
    wipe_jws = c.call("GET", f"{API}/me").json()["wipe"]
    org = superuser.execute("SELECT org_id FROM app.device WHERE id = %s", (device,)).fetchone()[0]
    url = f"{API}/devices/wipe-acks"
    # No token: the phone has none left.
    assert code(client.post(url, json={"ack": ack(DpopKey(), str(org), device, wipe_jws)})) == (400, "invalid_ack")
    assert code(client.post(url, json={"ack": ack(c.key, str(org), device, wipe_jws + "x")})) == (400, "invalid_ack")
    assert code(client.post(url, json={"ack": "not.a.jws"})) == (400, "invalid_ack")
    assert code(client.post(url, json={"ack": ack(c.key, str(org), device, wipe_jws, cmd="wipe")})) == (400, "invalid_ack")
    r = client.post(url, json={"ack": ack(c.key, str(org), device, wipe_jws)})
    assert r.status_code == 204, r.text
    d = client.get(f"{API}/devices/{device}", headers=admin()).json()
    assert d["status"] == "wiped" and d["wipe_confirmed_at"]
    [a] = audits(superuser, "device.wipe_confirmed", device)
    assert a["wiped_at"] == "2026-12-23T10:00:00Z"
    # Sending it again (a retry after a lost answer) changes nothing.
    assert client.post(url, json={"ack": ack(c.key, str(org), device, wipe_jws)}).status_code == 204
    assert len(audits(superuser, "device.wipe_confirmed", device)) == 1


def test_an_ack_for_a_device_with_no_wipe_is_not_found(client, superuser):
    c, device = phone(client)
    org = superuser.execute("SELECT org_id FROM app.device WHERE id = %s", (device,)).fetchone()[0]
    r = client.post(f"{API}/devices/wipe-acks", json={"ack": ack(c.key, str(org), device, "x")})
    assert code(r) == (404, "not_found")
    # Naming another org than the device's finds nothing either (row-level security).
    revoke(client, device, wipe=True)
    other = superuser.execute("SELECT id FROM app.org WHERE slug = 'org-b'").fetchone()[0]
    assert code(client.post(f"{API}/devices/wipe-acks", json={"ack": ack(c.key, str(other), device, "x")})) == (404, "not_found")


def test_the_device_list_shows_each_state(client):
    live_c, live = phone(client)
    _, gone = phone(client)
    revoke(client, gone, wipe=True)
    sup = admin(roles=("supervisor",))
    listed = {d["device_id"]: d["status"] for d in client.get(f"{API}/devices", headers=sup).json()["devices"]}
    assert listed[live] == "live" and listed[gone] == "wipe_pending"
    pending = client.get(f"{API}/devices", headers=sup, params={"status": "wipe_pending"}).json()["devices"]
    assert gone in {d["device_id"] for d in pending} and live not in {d["device_id"] for d in pending}
    mine = client.get(f"{API}/devices", headers=sup, params={"user_id": _user_id(client, live_c)}).json()["devices"]
    assert [d["device_id"] for d in mine] == [live]
    assert code(client.get(f"{API}/devices", headers=admin(roles=("field_worker",)))) == (403, "forbidden")
    assert code(client.get(f"{API}/devices/{live}", headers=admin(org="B"))) == (404, "not_found")
    # The attestation challenge is still its own route, not a device id.
    assert client.get(f"{API}/devices/attestation-challenge").status_code == 200


def _user_id(client, c: DpopCaller) -> str:
    return c.call("GET", f"{API}/me").json()["user"]["id"]
