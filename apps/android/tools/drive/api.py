"""A dispatcher's console for the drive test: the dev stack's API as `supervisor`, with DPoP.

The org requires DPoP-bound tokens whose key belongs to an enrolled device (deps.resolve), so the console
does what the phone does with a software key: a password grant through the dev realm's CLI client (turned
on with `deploy/dev-cli.sh on`; the phone's client has no direct grant) bound to a P-256 key, then
`POST /devices` with that key after `fieldvoice-admin allow-unattested` has let one unattested enrolment
through. Only for a local dev stack: the password grant is off everywhere else.
"""

from __future__ import annotations

import base64
import hashlib
import json
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Any

import jwt
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec

CLIENT = "fieldvoice-dev-cli"
ORG = "dev-org"


def b64u(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def read_env(path: Path) -> dict[str, str]:
    out = {}
    for line in path.read_text().splitlines():
        if "=" in line and not line.lstrip().startswith("#"):
            k, v = line.split("=", 1)
            out[k.strip()] = v.split(" #")[0].strip()
    return out


class Key:
    """A P-256 DPoP key (RFC 9449), as the phone's Keystore key would be."""

    def __init__(self) -> None:
        self.private = ec.generate_private_key(ec.SECP256R1())
        n = self.private.public_key().public_numbers()
        self.jwk = {"kty": "EC", "crv": "P-256", "x": b64u(n.x.to_bytes(32, "big")), "y": b64u(n.y.to_bytes(32, "big"))}
        canonical = json.dumps({k: self.jwk[k] for k in ("crv", "kty", "x", "y")}, separators=(",", ":"))
        self.jkt = b64u(hashlib.sha256(canonical.encode()).digest())

    def spki_b64(self) -> str:
        der = self.private.public_key().public_bytes(serialization.Encoding.DER,
                                                     serialization.PublicFormat.SubjectPublicKeyInfo)
        return base64.b64encode(der).decode()

    def proof(self, htm: str, htu: str, nonce: str | None = None, access_token: str | None = None) -> str:
        claims: dict[str, Any] = {"htm": htm, "htu": htu, "iat": int(time.time()), "jti": str(uuid.uuid4())}
        if nonce:
            claims["nonce"] = nonce
        if access_token:
            claims["ath"] = b64u(hashlib.sha256(access_token.encode()).digest())
        return jwt.encode(claims, self.private, algorithm="ES256", headers={"typ": "dpop+jwt", "jwk": self.jwk})


class ApiError(RuntimeError):
    def __init__(self, status: int, body: Any, what: str) -> None:
        super().__init__(f"{what}: {status} {body}")
        self.status, self.body = status, body


class Console:
    """The dispatcher. [origin] is FV_PUBLIC_URL (DPoP's `htu` and the tokens' issuer use it)."""

    def __init__(self, repo: Path, origin: str, password: str, user: str = "supervisor") -> None:
        self.repo, self.origin, self.password, self.user = repo, origin.rstrip("/"), password, user
        self.key = Key()
        self.token: str | None = None
        self.expires_at = 0.0
        self.nonce: str | None = None   # the API's DPoP nonce, kept between calls
        self.install_id = f"drive-dispatch-{uuid.uuid4().hex[:12]}"

    # ---- sign-in -------------------------------------------------------------------------------------

    def sign_in(self) -> None:
        self.grant()
        # One unattested enrolment for this console's key, then enrol it like a phone would.
        self.admin("allow-unattested", ORG, self.install_id, "drive test dispatcher console")
        self.call("POST", "/devices", {
            "install_id": self.install_id, "platform": "android", "manufacturer": "drive-test",
            "model": "dispatcher-console", "os_sdk": 35, "app_version": "drive-test",
            "public_key_spki": self.key.spki_b64()})

    def grant(self) -> None:
        """A DPoP-bound access token by the password grant (dev CLI client). Tokens last minutes, so
        [call] takes a new one before the old one expires; the device stays enrolled (same key)."""
        url = f"{self.origin}/auth/realms/fieldvoice/protocol/openid-connect/token"
        fields = {"client_id": CLIENT, "grant_type": "password", "username": self.user,
                  "password": self.password, "scope": "read organization"}
        nonce = None
        for _ in range(2):
            req = urllib.request.Request(url, urllib.parse.urlencode(fields).encode(), {
                "Content-Type": "application/x-www-form-urlencoded", "DPoP": self.key.proof("POST", url, nonce)})
            try:
                with urllib.request.urlopen(req, timeout=30) as r:
                    grant = json.loads(r.read())
                    break
            except urllib.error.HTTPError as e:
                body = json.loads(e.read() or b"{}")
                if body.get("error") == "use_dpop_nonce" and nonce is None:
                    nonce = e.headers.get("DPoP-Nonce")
                    continue
                hint = " (is the dev CLI client on? deploy/dev-cli.sh on)" if body.get("error") in (
                    "unauthorized_client", "invalid_client") else ""
                raise ApiError(e.code, body, f"password grant for {self.user}{hint}") from None
        else:
            raise ApiError(400, {}, "password grant nonce retry")
        if grant.get("token_type", "").lower() != "dpop":
            raise ApiError(200, grant.get("token_type"), "the grant is not DPoP-bound")
        self.token = grant["access_token"]
        self.expires_at = time.monotonic() + float(grant.get("expires_in", 300))

    # ---- calls ---------------------------------------------------------------------------------------

    def call(self, method: str, path: str, body: Any = None, headers: dict[str, str] | None = None,
             ok: tuple[int, ...] = (200, 201)) -> Any:
        """One API call; a `use_dpop_nonce` answer is retried once with the new nonce."""
        assert self.token, "sign_in first"
        if time.monotonic() > self.expires_at - 30:
            self.grant()
        url = f"{self.origin}/api/v1{path}"
        htu = url.split("?", 1)[0]
        data = None if body is None else json.dumps(body).encode()
        for attempt in range(2):
            h = {"Authorization": f"DPoP {self.token}", "DPoP": self.key.proof(method, htu, self.nonce, self.token),
                 "Accept": "application/json", **(headers or {})}
            if data is not None:
                h["Content-Type"] = "application/json"
            req = urllib.request.Request(url, data, h, method=method)
            try:
                with urllib.request.urlopen(req, timeout=30) as r:
                    self.nonce = r.headers.get("DPoP-Nonce") or self.nonce
                    raw = r.read()
                    status, out = r.status, (json.loads(raw) if raw else None)
            except urllib.error.HTTPError as e:
                raw = e.read()
                try:
                    out = json.loads(raw) if raw else None
                except ValueError:
                    out = raw.decode(errors="replace")
                status = e.code
                fresh = e.headers.get("DPoP-Nonce")
                if fresh:
                    self.nonce = fresh
                code = out.get("code") if isinstance(out, dict) else None
                if status == 401 and code == "use_dpop_nonce" and attempt == 0:
                    continue
            if status not in ok:
                raise ApiError(status, out, f"{method} {path}")
            return out
        raise ApiError(401, None, f"{method} {path}: nonce retry")

    # ---- the stack's admin CLI -----------------------------------------------------------------------

    def compose(self, *args: str, stdin: bytes | None = None) -> str:
        cmd = ["docker", "compose", "-f", str(self.repo / "deploy" / "docker-compose.yml"), *args]
        r = subprocess.run(cmd, input=stdin, capture_output=True, timeout=300)
        if r.returncode != 0:
            raise RuntimeError(f"{' '.join(args[:3])}: {r.stderr.decode()[-2000:]}")
        return r.stdout.decode()

    def admin(self, *args: str) -> str:
        return self.compose("exec", "-T", "api", "fieldvoice-admin", *args)

    def psql(self, sql: str) -> list[dict[str, Any]]:
        """Rows as dicts, read as the database superuser (no RLS): for checks only, never for actions."""
        wrapped = f"SELECT coalesce(json_agg(q), '[]'::json) FROM ({sql}) q"
        out = self.compose("exec", "-T", "db", "psql", "-U", "postgres", "-d", "fieldvoice", "-At", "-c", wrapped)
        return json.loads(out.strip() or "[]")
