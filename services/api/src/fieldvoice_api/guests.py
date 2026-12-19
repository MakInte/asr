"""Storm guest accounts in the appliance's own Keycloak (plan 3.7).

`KeycloakGuests` talks only to the local Keycloak (Compose service `idp`) through its admin REST API,
as the confidential client `fieldvoice-guests` (service account with realm-management user roles). It
makes a local account with a one-time password the guest must change at first sign-in, gives it the
`field_worker` role and puts it in the org's Keycloak organization, so its tokens carry the org.
`disable` turns an account off when it ends. Nothing here leaves the appliance.

Tests use `MemoryGuests`.
"""

from __future__ import annotations

import asyncio
import json
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass, field
from datetime import datetime
from typing import Protocol


class GuestsUnavailable(RuntimeError):
    """Keycloak isn't configured or didn't answer."""


class GuestAccounts(Protocol):
    async def create(self, *, kc_org_id: str | None, org_alias: str, username: str, display_name: str,
                     email: str | None, password: str, expires_at: datetime) -> str: ...
    async def disable(self, kc_user_id: str) -> None: ...


@dataclass
class MemoryGuests:
    """Tests only: accounts in a dict."""

    accounts: dict[str, dict] = field(default_factory=dict)
    fail: bool = False

    async def create(self, *, kc_org_id, org_alias, username, display_name, email, password, expires_at) -> str:
        if self.fail:
            raise GuestsUnavailable("keycloak is down")
        kc_id = f"kc-guest-{len(self.accounts) + 1}-{username}"
        self.accounts[kc_id] = {"org": kc_org_id or org_alias, "username": username, "name": display_name,
                                "email": email, "password": password, "expires_at": expires_at, "enabled": True}
        return kc_id

    async def disable(self, kc_user_id: str) -> None:
        self.accounts[kc_user_id]["enabled"] = False


class KeycloakGuests:
    def __init__(self, base_url: str, realm: str, client_id: str, client_secret: str, timeout_s: float = 10) -> None:
        self.base, self.realm, self.client_id, self.secret = base_url.rstrip("/"), realm, client_id, client_secret
        self.timeout = timeout_s

    def _call(self, method: str, path: str, body=None, token: str | None = None, form: dict | None = None):
        url = self.base + path
        data, headers = None, {}
        if form is not None:
            data = urllib.parse.urlencode(form).encode()
            headers["Content-Type"] = "application/x-www-form-urlencoded"
        elif body is not None:
            data = json.dumps(body).encode()
            headers["Content-Type"] = "application/json"
        if token:
            headers["Authorization"] = f"Bearer {token}"
        req = urllib.request.Request(url, data=data, method=method, headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as r:  # noqa: S310 - the local idp only
                raw = r.read()
                return r.status, dict(r.headers), (json.loads(raw) if raw else None)
        except urllib.error.HTTPError as e:
            raise GuestsUnavailable(f"keycloak {method} {path}: {e.code} {e.read()[:200]!r}") from e
        except (urllib.error.URLError, TimeoutError, OSError) as e:
            raise GuestsUnavailable(f"keycloak unreachable: {e}") from e

    def _token(self) -> str:
        _, _, tok = self._call("POST", f"/realms/{self.realm}/protocol/openid-connect/token",
                               form={"grant_type": "client_credentials", "client_id": self.client_id,
                                     "client_secret": self.secret})
        return tok["access_token"]

    def _create(self, kc_org_id, org_alias, username, display_name, email, password, expires_at) -> str:
        tok = self._token()
        admin = f"/admin/realms/{self.realm}"
        _, headers, _ = self._call("POST", f"{admin}/users", token=tok, body={
            "username": username, "enabled": True, "firstName": display_name[:100], "email": email,
            "emailVerified": False, "requiredActions": ["UPDATE_PASSWORD"],
            "credentials": [{"type": "password", "value": password, "temporary": True}],
            "attributes": {"fv_storm_guest": ["true"], "fv_guest_expires_at": [expires_at.isoformat()]}})
        location = headers.get("Location") or headers.get("location") or ""
        user_id = location.rstrip("/").rsplit("/", 1)[-1]
        if not user_id:
            raise GuestsUnavailable("keycloak made the user but didn't say its id")
        _, _, role = self._call("GET", f"{admin}/roles/field_worker", token=tok)
        self._call("POST", f"{admin}/users/{user_id}/role-mappings/realm", token=tok, body=[role])
        org_id = kc_org_id
        if not org_id:
            _, _, found = self._call("GET", f"{admin}/organizations?search={urllib.parse.quote(org_alias)}&exact=true",
                                     token=tok)
            org_id = next((o["id"] for o in found or [] if o.get("alias") == org_alias), None)
        if not org_id:
            raise GuestsUnavailable(f"no keycloak organization {org_alias!r}")
        self._call("POST", f"{admin}/organizations/{org_id}/members", token=tok, body=user_id)
        return user_id

    async def create(self, *, kc_org_id, org_alias, username, display_name, email, password, expires_at) -> str:
        return await asyncio.to_thread(self._create, kc_org_id, org_alias, username, display_name, email, password,
                                       expires_at)

    async def disable(self, kc_user_id: str) -> None:
        def go():
            tok = self._token()
            self._call("PUT", f"/admin/realms/{self.realm}/users/{kc_user_id}", token=tok, body={"enabled": False})
            self._call("POST", f"/admin/realms/{self.realm}/users/{kc_user_id}/logout", token=tok)

        await asyncio.to_thread(go)


def from_settings(settings) -> GuestAccounts | None:
    if not (settings.kc_admin_url and settings.kc_guest_client_secret):
        return None
    return KeycloakGuests(settings.kc_admin_url, settings.kc_realm, settings.kc_guest_client_id,
                          settings.kc_guest_client_secret)
