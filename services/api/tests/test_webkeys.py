"""Web keys: the console's browser DPoP keys (Rscribe plan T7.35 B1, FUR §3.2, §9 B1)."""

from __future__ import annotations

import json
import time
from pathlib import Path

from fastapi.testclient import TestClient

from fieldvoice_api.webkeys import MAX_LIVE_KEYS

from .conftest import DpopCaller, DpopKey, mint

PATH = "/api/v1/web-keys"


class Browser(DpopCaller):
    """A console user: tokens bound to a WebCrypto key, signed in `age` seconds ago (None: no auth_time)."""

    def __init__(self, client: TestClient, roles=("supervisor",), *, org: str = "A", key: DpopKey | None = None,
                 sub: str | None = None, age: int | None = 0) -> None:
        super().__init__(client, org, roles, key)
        if sub is not None:
            self.sub = sub
        extra = {} if age is None else {"auth_time": int(time.time()) - age}
        self.tokens = {"read": mint(self.sub, org, "openid read", roles, cnf={"jkt": self.key.jkt}, **extra)}

    def register(self, label: str = "Chrome on desk 4"):
        return self.call("POST", PATH, json={"label": label})

    def as_role(self, *roles: str, age: int | None = 0) -> Browser:
        """The same person and browser key, with a new token carrying other roles."""
        return Browser(self.client, roles, org=self.org, key=self.key, sub=self.sub, age=age)


def code(r) -> tuple[int, str]:
    return r.status_code, r.json().get("code")


def audits(superuser, action: str, subject: str) -> list[dict]:
    return [d for (d,) in superuser.execute(
        "SELECT detail FROM app.audit_event WHERE action = %s AND subject = %s", (action, subject)).fetchall()]


def test_an_unregistered_browser_key_is_refused(client):
    b = Browser(client)
    assert code(b.call("GET", "/api/v1/storm-events")) == (403, "device_key_unknown")


def test_a_supervisor_registers_a_key_and_then_uses_it(client, superuser):
    b = Browser(client)
    r = b.register()
    assert r.status_code == 201, r.text
    key = r.json()
    assert key["jkt"] == b.key.jkt and key["label"] == "Chrome on desk 4" and key["current"] is True
    assert key["revoked_at"] is None and key["last_used_at"] is not None
    assert r.headers["cache-control"] == "no-store"
    assert audits(superuser, "web_key.registered", key["id"])[0]["jkt"] == b.key.jkt
    # The key now counts like an enrolled device's.
    assert b.call("GET", "/api/v1/storm-events").status_code == 200
    listed = b.call("GET", PATH).json()["keys"]
    assert [k["id"] for k in listed] == [key["id"]] and listed[0]["current"]
    # Registering it again changes nothing and isn't audited again.
    again = b.register("another name")
    assert (again.status_code, again.json()["id"], again.json()["label"]) == (200, key["id"], "Chrome on desk 4")
    assert len(audits(superuser, "web_key.registered", key["id"])) == 1


def test_registering_needs_a_fresh_sign_in(client):
    assert code(Browser(client, age=None).register()) == (401, "step_up_required")
    assert code(Browser(client, age=24 * 3600).register()) == (401, "step_up_required")


def test_registering_needs_a_dpop_bound_token(client):
    bearer = {"Authorization": f"Bearer {mint('user-bearer', 'A', 'openid read', ('admin',), auth_time=int(time.time()))}"}
    assert code(client.post(PATH, headers=bearer, json={})) == (400, "dpop_required")


def test_field_workers_get_no_web_key(client):
    assert code(Browser(client, ("field_worker",)).register()) == (403, "forbidden")


def test_a_key_works_only_while_its_user_holds_an_oversight_role(client):
    b = Browser(client)
    assert b.register().status_code == 201
    demoted = b.as_role("field_worker")
    assert code(demoted.call("GET", "/api/v1/storm-events")) == (403, "web_key_role")
    assert b.as_role("auditor").call("GET", PATH).status_code == 200   # promoted back (another oversight role)


def test_someone_elses_key_is_neither_usable_nor_registrable(client):
    a = Browser(client)
    assert a.register().status_code == 201
    b = Browser(client, key=a.key)   # another user whose tokens are bound to the same key
    assert code(b.call("GET", "/api/v1/storm-events")) == (403, "device_key_unknown")
    assert code(b.register()) == (409, "key_in_use")


def test_a_device_key_is_not_a_web_key(client):
    b = Browser(client)
    b.enrol()   # the same key enrolled as a device (with attestation)
    assert code(b.register()) == (409, "key_is_a_device")


def test_live_keys_are_limited_per_user(client):
    first = Browser(client)
    ids = [first.register().json()["id"]]
    for _ in range(MAX_LIVE_KEYS - 1):
        ids.append(Browser(client, sub=first.sub).register().json()["id"])
    extra = Browser(client, sub=first.sub)
    assert code(extra.register()) == (409, "too_many_keys")
    assert first.call("DELETE", f"{PATH}/{ids[-1]}").status_code == 204
    assert extra.register().status_code == 201


def test_a_revoked_key_stays_revoked(client, superuser):
    b = Browser(client)
    kid = b.register().json()["id"]
    other = Browser(client, sub=b.sub)
    assert other.register().status_code == 201
    assert other.call("DELETE", f"{PATH}/{kid}").status_code == 204   # revoked from the user's other browser
    assert audits(superuser, "web_key.revoked", kid)[0]["jkt"] == b.key.jkt
    assert code(b.call("GET", "/api/v1/storm-events")) == (403, "web_key_revoked")
    assert code(b.as_role("supervisor").register()) == (403, "web_key_revoked")   # even after a fresh sign-in
    assert other.call("DELETE", f"{PATH}/{kid}").status_code == 204                # a second revoke is a no-op
    assert len(audits(superuser, "web_key.revoked", kid)) == 1
    [row] = [k for k in other.call("GET", PATH).json()["keys"] if k["id"] == kid]
    assert row["revoked_at"] and row["revoked_by"] == row["user_id"] and not row["current"]


def test_an_admin_sees_and_revokes_anyones_key_and_a_supervisor_only_their_own(client):
    sup, peer, admin = Browser(client), Browser(client), Browser(client, ("admin",))
    kid = sup.register().json()["id"]
    assert peer.register().status_code == 201 and admin.register().status_code == 201
    assert kid not in {k["id"] for k in peer.call("GET", PATH).json()["keys"]}
    assert code(peer.call("DELETE", f"{PATH}/{kid}")) == (404, "not_found")
    assert kid in {k["id"] for k in admin.call("GET", PATH).json()["keys"]}
    assert admin.call("DELETE", f"{PATH}/{kid}").status_code == 204
    assert code(sup.call("GET", PATH)) == (403, "web_key_revoked")


def test_keys_are_per_org(client):
    a = Browser(client)
    kid = a.register().json()["id"]
    admin_b = Browser(client, ("admin",), org="B")
    assert admin_b.register().status_code == 201
    assert kid not in {k["id"] for k in admin_b.call("GET", PATH).json()["keys"]}
    assert code(admin_b.call("DELETE", f"{PATH}/{kid}")) == (404, "not_found")


def test_the_realm_has_the_console_client():
    """The browser client: PKCE, DPoP-bound, read only, redirects on the site itself (FUR §3.1)."""
    realm = json.loads((Path(__file__).parents[3] / "deploy" / "keycloak" / "realm-fieldvoice.json").read_text())
    [web] = [c for c in realm["clients"] if c["clientId"] == "fieldvoice-web"]
    assert web["publicClient"] and web["standardFlowEnabled"] and not web["directAccessGrantsEnabled"]
    assert not web["implicitFlowEnabled"] and web["redirectUris"] == ["/console/*"]
    assert web["attributes"]["pkce.code.challenge.method"] == "S256"
    assert web["attributes"]["dpop.bound.access.tokens"] == "true"
    assert set(web["optionalClientScopes"]) == {"read", "organization"}   # no upload, no offline_access


def test_the_realm_imports_into_a_fresh_keycloak():
    """Keycloak keeps most realm strings (descriptions, names, redirect URIs) in varchar(255): a longer one
    stops a fresh import ("value too long"), which an existing stack never notices."""
    realm = json.loads((Path(__file__).parents[3] / "deploy" / "keycloak" / "realm-fieldvoice.json").read_text())
    long = []

    def walk(o, path):
        if isinstance(o, dict):
            for k, v in o.items():
                walk(v, f"{path}.{k}")
        elif isinstance(o, list):
            for i, v in enumerate(o):
                walk(v, f"{path}[{i}]")
        elif isinstance(o, str) and len(o) > 255 and "attributes" not in path:
            long.append(path)

    walk(realm, "realm")
    assert long == []


def test_a_dispatcher_signs_in_to_the_console(client):
    """T7.35: the dispatcher is a console role (auth.WEB_ROLES)."""
    b = Browser(client, ("dispatcher",))
    assert b.register().status_code == 201
    assert b.call("GET", "/api/v1/queue").status_code == 200
