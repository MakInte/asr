"""DPoP spike against the dev Keycloak (plan 13 T5.1; 12 open question 1; 10 §13).

Checks, for a public client, that Keycloak:
  1. binds a token grant to the proof key (`cnf.jkt` on the access token, `token_type` DPoP);
  2. keeps the binding when the refresh token is rotated;
  3. refuses a refresh with no proof, and with a proof from another key;
  4. kills the whole grant when an old refresh token is reused;
  5. revokes a bound refresh token.

It uses the dev CLI client's password grant (the phone's client has no direct grant), so it tests
Keycloak's binding rules, not the phone. That client is imported off; usage, with the dev stack up and
local (not behind the tunnel):

    deploy/dev-cli.sh on
    cd services/api && uv run python ../../deploy/dpop-spike.py
    deploy/dev-cli.sh off
"""

from __future__ import annotations

import base64
import hashlib
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path

import jwt
from cryptography.hazmat.primitives.asymmetric import ec

ENV = dict(
    line.split("=", 1)
    for line in (Path(__file__).parent / ".env").read_text().splitlines()
    if "=" in line and not line.startswith("#")
)
BASE = os.environ.get("FV_PUBLIC_URL", ENV["FV_PUBLIC_URL"]) + "/auth/realms/fieldvoice/protocol/openid-connect"
TOKEN, REVOKE = f"{BASE}/token", f"{BASE}/revoke"
CLIENT = "fieldvoice-dev-cli"


def b64(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


class Key:
    def __init__(self) -> None:
        self.private = ec.generate_private_key(ec.SECP256R1())
        n = self.private.public_key().public_numbers()
        self.jwk = {"kty": "EC", "crv": "P-256", "x": b64(n.x.to_bytes(32, "big")), "y": b64(n.y.to_bytes(32, "big"))}
        canonical = json.dumps({k: self.jwk[k] for k in ("crv", "kty", "x", "y")}, separators=(",", ":"))
        self.jkt = b64(hashlib.sha256(canonical.encode()).digest())

    def proof(self, htm: str, htu: str, nonce: str | None = None) -> str:
        claims = {"htm": htm, "htu": htu, "iat": int(time.time()), "jti": str(uuid.uuid4())}
        if nonce:
            claims["nonce"] = nonce
        return jwt.encode(claims, self.private, algorithm="ES256", headers={"typ": "dpop+jwt", "jwk": self.jwk})


def post(url: str, fields: dict[str, str], key: Key | None) -> tuple[int, dict, dict]:
    """POST a form; with [key], add a proof and retry once on a `use_dpop_nonce` challenge."""
    nonce = None
    for _ in range(2):
        headers = {"Content-Type": "application/x-www-form-urlencoded"}
        if key:
            headers["DPoP"] = key.proof("POST", url, nonce)
        req = urllib.request.Request(url, urllib.parse.urlencode(fields).encode(), headers)
        try:
            with urllib.request.urlopen(req) as r:
                body = r.read()
                return r.status, dict(r.headers), json.loads(body) if body else {}
        except urllib.error.HTTPError as e:
            body = json.loads(e.read() or b"{}")
            if key and body.get("error") == "use_dpop_nonce" and e.headers.get("DPoP-Nonce") and nonce is None:
                nonce = e.headers["DPoP-Nonce"]
                continue
            return e.code, dict(e.headers), body
    raise AssertionError("nonce retry loop")


def claims(token: str) -> dict:
    return jwt.decode(token, options={"verify_signature": False})


def check(name: str, ok: bool, detail: object = "") -> bool:
    print(f"{'PASS' if ok else 'FAIL'}  {name}  {detail}")
    return ok


def main() -> int:
    key, other = Key(), Key()
    login = {"client_id": CLIENT, "grant_type": "password", "username": "worker",
             "password": ENV["FV_DEV_PASSWORD"], "scope": "upload organization"}
    results = []

    status, headers, grant = post(TOKEN, login, key)
    results.append(check("password grant with a proof", status == 200, status if status != 200 else ""))
    if status != 200:
        print(grant)
        return 1
    at = claims(grant["access_token"])
    results.append(check("token_type is DPoP", grant.get("token_type", "").lower() == "dpop", grant.get("token_type")))
    results.append(check("access token cnf.jkt = proof key", at.get("cnf", {}).get("jkt") == key.jkt, at.get("cnf")))
    rt = grant["refresh_token"]

    refresh = {"client_id": CLIENT, "grant_type": "refresh_token", "refresh_token": rt}
    status, _, body = post(TOKEN, refresh, None)
    results.append(check("refresh with no proof is refused", status == 400, f"{status} {body.get('error')}"))
    status, _, body = post(TOKEN, refresh, other)
    results.append(check("refresh with another key is refused", status == 400, f"{status} {body.get('error')}"))

    status, _, body = post(TOKEN, refresh, key)
    results.append(check("refresh with the bound key works", status == 200, status if status != 200 else ""))
    if status == 200:
        at2 = claims(body["access_token"])
        results.append(check("rotated access token keeps cnf.jkt", at2.get("cnf", {}).get("jkt") == key.jkt, at2.get("cnf")))
        rotated = body["refresh_token"]
        results.append(check("refresh token rotated", rotated != rt))
        status, _, body = post(TOKEN, refresh, key)
        results.append(check("old refresh token is refused after rotation", status == 400, f"{status} {body.get('error')}"))

        status, _, body = post(TOKEN, {**refresh, "refresh_token": rotated}, key)
        results.append(check("reuse of an old token also kills the rotated one", status == 400,
                             f"{status} {body.get('error')}"))

    # Revocation, on a fresh grant (the one above is dead). Keycloak doesn't check a proof here:
    # only the token's holder can revoke it, so that is harmless. The phone sends one anyway.
    status, _, grant = post(TOKEN, login, key)
    rt = grant["refresh_token"]
    status, _, body = post(REVOKE, {"client_id": CLIENT, "token": rt, "token_type_hint": "refresh_token"}, None)
    results.append(check("revocation (no proof needed)", status == 200 and not body, f"{status} {body or ''}"))
    status, _, body = post(TOKEN, {**refresh, "refresh_token": rt}, key)
    results.append(check("revoked refresh token is refused", status == 400, f"{status} {body.get('error')}"))

    print(f"\n{sum(results)}/{len(results)} checks passed")
    return 0 if all(results) else 1


if __name__ == "__main__":
    sys.exit(main())
