"""DPoP proofs on API calls (RFC 9449 §4.3, §7; 10 §6.3; plan 13 T5.2).

A DPoP-bound access token (`cnf.jkt`, issued by Keycloak since T5.1) comes as `Authorization: DPoP <at>`
with a `DPoP` proof signed by the device key. A proof is accepted once: right `typ`, `alg` and public
JWK; a valid signature; `htm` and `htu` naming this request; `iat` inside the window; `ath` hashing this
token; a nonce this server issued recently; and a `jti` not seen before. The caller then checks the key's
thumbprint against the token's `cnf.jkt` and against a device enrolled with that key (deps.resolve).

Nonces are stateless: base64url(issued-at ‖ HMAC). Every response carries the current one in `DPoP-Nonce`,
so a client signs its next proof with it and only its first call after a quiet spell costs a 401
`use_dpop_nonce` round trip. The `jti` cache is in this process; with several API replicas a proof could
be replayed once per replica inside the `iat` window, which the nonce TTL also bounds (noted in 13-progress).
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import secrets
import struct
import threading
import time
from collections.abc import Callable
from typing import Any
from urllib.parse import urlsplit, urlunsplit

import jwt
from jwt.algorithms import ECAlgorithm

from .problems import ApiError

ALGS = ("ES256",)
CHALLENGE = f'DPoP algs="{" ".join(ALGS)}"'
MAX_PROOF = 8 * 1024


def b64u(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def _b64u_decode(s: str) -> bytes:
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def jwk_thumbprint(jwk: dict[str, Any]) -> str:
    """RFC 7638 SHA-256 thumbprint of an EC public JWK (the required members, sorted, no whitespace)."""
    canonical = json.dumps({k: jwk[k] for k in ("crv", "kty", "x", "y")}, separators=(",", ":"), sort_keys=True)
    return b64u(hashlib.sha256(canonical.encode()).digest())


def ath(access_token: str) -> str:
    return b64u(hashlib.sha256(access_token.encode("ascii")).digest())


def normalize_uri(uri: str) -> str:
    """RFC 3986 §6.2.2–6.2.3 normalisation as far as `htu` needs it: case of scheme and host, default
    port, empty path; query and fragment dropped (RFC 9449 §4.3 check 9)."""
    p = urlsplit(uri)
    scheme, host = p.scheme.lower(), (p.hostname or "").lower()
    port = p.port
    if port is not None and (scheme, port) not in (("http", 80), ("https", 443)):
        host = f"{host}:{port}"
    return urlunsplit((scheme, host, p.path or "/", "", ""))


def error(code: str, detail: str, *, status: int = 401, nonce: str | None = None) -> ApiError:
    """401 with an RFC 9449 §7.1 challenge. `code` doubles as the challenge's `error`."""
    challenge = f'{CHALLENGE}, error="{code}", error_description="{detail}"'
    headers = {"WWW-Authenticate": challenge}
    if nonce:
        headers["DPoP-Nonce"] = nonce
    return ApiError(status, code, detail, headers=headers)


class Nonces:
    """Server nonces (RFC 9449 §8). A new one every `ttl/4` seconds; each is accepted for `ttl` seconds."""

    def __init__(self, secret: bytes | None, ttl: int, clock: Callable[[], float]) -> None:
        self.secret, self.ttl, self.clock = secret or secrets.token_bytes(32), ttl, clock
        self.step = max(1, ttl // 4)

    def _mac(self, payload: bytes) -> bytes:
        return hmac.new(self.secret, payload, hashlib.sha256).digest()[:16]

    def current(self) -> str:
        now = int(self.clock())
        payload = struct.pack(">Q", now - now % self.step)
        return b64u(payload + self._mac(payload))

    def valid(self, nonce: object) -> bool:
        if not isinstance(nonce, str) or len(nonce) > 64:
            return False
        try:
            raw = _b64u_decode(nonce)
        except ValueError:
            return False
        if len(raw) != 24 or not hmac.compare_digest(raw[8:], self._mac(raw[:8])):
            return False
        age = self.clock() - struct.unpack(">Q", raw[:8])[0]
        return 0 <= age <= self.ttl


class JtiCache:
    """`jti`s seen inside the window (RFC 9449 §11.1), per key. Thread-safe; expired entries are pruned."""

    def __init__(self, clock: Callable[[], float], max_entries: int = 200_000) -> None:
        self.clock, self.max = clock, max_entries
        self.seen: dict[str, float] = {}
        self.lock = threading.Lock()
        self.pruned = 0.0

    def first_use(self, key: str, ttl: float) -> bool:
        now = self.clock()
        with self.lock:
            if now - self.pruned > 10 or len(self.seen) >= self.max:
                self.seen = {k: exp for k, exp in self.seen.items() if exp > now}
                self.pruned = now
            if self.seen.get(key, 0) > now:
                return False
            if len(self.seen) >= self.max:  # flooded with live proofs: refuse rather than forget one
                raise ApiError(503, "dependency_unavailable", "DPoP replay cache full", headers={"Retry-After": "5"})
            self.seen[key] = now + ttl
            return True


class DpopChecker:
    def __init__(self, *, iat_window: int = 60, nonce_ttl: int = 300, nonce_secret: bytes | None = None,
                 require_nonce: bool = True, clock: Callable[[], float] = time.time) -> None:
        self.window, self.require_nonce, self.clock = iat_window, require_nonce, clock
        self.nonces = Nonces(nonce_secret, nonce_ttl, clock)
        self.jtis = JtiCache(clock)

    def check(self, proofs: list[str], *, method: str, uri: str, access_token: str) -> str:
        """The proof's key thumbprint, or an `ApiError`. `uri` is the request's target URI as the client
        must have named it."""
        if len(proofs) != 1:
            raise error("invalid_dpop_proof", "exactly one DPoP header is required")
        proof = proofs[0]
        if len(proof) > MAX_PROOF:
            raise error("invalid_dpop_proof", "DPoP proof too large")
        try:
            header = jwt.get_unverified_header(proof)
        except jwt.InvalidTokenError:
            raise error("invalid_dpop_proof", "DPoP proof is not a JWS") from None
        jwk = header.get("jwk")
        if header.get("typ") != "dpop+jwt" or header.get("alg") not in ALGS:
            raise error("invalid_dpop_proof", "DPoP proof typ or alg not allowed")
        if (not isinstance(jwk, dict) or "d" in jwk or jwk.get("kty") != "EC" or jwk.get("crv") != "P-256"
                or not isinstance(jwk.get("x"), str) or not isinstance(jwk.get("y"), str)):
            raise error("invalid_dpop_proof", "DPoP proof jwk must be a public P-256 key")
        try:
            key = ECAlgorithm.from_jwk(json.dumps(jwk))
            claims = jwt.decode(proof, key, algorithms=list(ALGS), options={
                "verify_aud": False, "verify_iat": False, "verify_exp": False, "verify_nbf": False,
                "require": ["jti", "htm", "htu", "iat"]})
        except (jwt.InvalidTokenError, ValueError, TypeError):
            raise error("invalid_dpop_proof", "DPoP proof signature or claims invalid") from None

        jti, iat = claims["jti"], claims["iat"]
        if not isinstance(jti, str) or not 8 <= len(jti) <= 128:
            raise error("invalid_dpop_proof", "DPoP proof jti invalid")
        if claims["htm"] != method:
            raise error("invalid_dpop_proof", "DPoP proof htm does not match the request method")
        if not isinstance(claims["htu"], str) or normalize_uri(claims["htu"]) != normalize_uri(uri):
            raise error("invalid_dpop_proof", "DPoP proof htu does not match the request URI")
        if not isinstance(iat, int) or isinstance(iat, bool) or abs(self.clock() - iat) > self.window:
            raise error("invalid_dpop_proof", "DPoP proof iat outside the accepted window")
        sent_ath = claims.get("ath")
        if not isinstance(sent_ath, str) or not hmac.compare_digest(sent_ath, ath(access_token)):
            raise error("invalid_dpop_proof", "DPoP proof ath missing or not this token's hash")
        if self.require_nonce and not self.nonces.valid(claims.get("nonce")):
            raise error("use_dpop_nonce", "use the server's DPoP-Nonce", nonce=self.nonces.current())
        jkt = jwk_thumbprint(jwk)
        if not self.jtis.first_use(f"{jkt}:{jti}", 2 * self.window):
            raise error("invalid_dpop_proof", "DPoP proof replayed")
        return jkt
