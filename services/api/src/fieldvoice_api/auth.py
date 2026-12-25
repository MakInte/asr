"""Bearer-token verification against the Keycloak realm's JWKS (09 §2.1, 11 §3.3, 12 R5).

Two credentials reach the API: the user's normal token (scope `read`) and the upload-only token
(scope `upload`). Each route says which scopes it accepts; anything else is 403 `forbidden`.
The token's organization claim only *selects* an org; the org must exist in our DB (11 §3.1).

A token bound to a key (`cnf.jkt`, RFC 9449) must come as `Authorization: DPoP` with a proof from that
key (dpop.py, T5.2); sent as a bearer token it is refused (§7.1). Unbound bearer tokens still work unless
the org requires DPoP (deps.resolve).
"""

from __future__ import annotations

import hmac
from dataclasses import dataclass
from typing import Any, Protocol

import jwt
from jwt import PyJWK, PyJWKClient, PyJWKClientConnectionError, PyJWKSet

from .dpop import CHALLENGE, DpopChecker, Proof, error
from .problems import ApiError, unavailable

READ = "read"
UPLOAD = "upload"
#: `dispatcher` (T7.35) sits between field_worker and supervisor: watches the feed and roster, reads
#: recommendations and messages scouters, but moves no faults and manages nothing.
KNOWN_ROLES = ("field_worker", "dispatcher", "supervisor", "admin", "auditor")
#: Roles that may sign in to the console from a browser with a web key (T7.35 B1): the console roles.
WEB_ROLES = frozenset({"dispatcher", "supervisor", "admin", "auditor"})


@dataclass(frozen=True)
class Token:
    sub: str
    scopes: frozenset[str]
    org_id_claim: str | None     # Keycloak organization id ("Add organization id" mapper on)
    org_alias: str | None        # organization alias
    name: str
    roles: tuple[str, ...]
    jkt: str | None = None       # the DPoP key this request proved it holds; None for a bearer token
    proof: Proof | None = None   # its proof, whose jti deps.resolve records
    exp: int | None = None       # when it expires (epoch s): an event stream ends then
    auth_time: int | None = None  # when the user last signed in (epoch s, OIDC): step-up (deps.fresh_sign_in)


class KeySource(Protocol):
    def key_for(self, token: str) -> PyJWK: ...


class JwksKeySource:
    """The realm's JWKS over HTTPS, cached; a new `kid` triggers a refetch."""

    def __init__(self, url: str) -> None:
        self.client = PyJWKClient(url, cache_keys=True, lifespan=300, timeout=5)

    def key_for(self, token: str) -> Any:
        try:
            return self.client.get_signing_key_from_jwt(token)
        except PyJWKClientConnectionError as e:
            raise unavailable("JWKS unreachable") from e
        except jwt.PyJWKClientError as e:
            raise ApiError(401, "unauthenticated", "unknown signing key") from e


class StaticKeySource:
    """A fixed JWK set (tests)."""

    def __init__(self, jwks: dict[str, Any]) -> None:
        self.keys = {k.key_id: k for k in PyJWKSet.from_dict(jwks).keys}

    def key_for(self, token: str) -> Any:
        kid = jwt.get_unverified_header(token).get("kid")
        if kid not in self.keys:
            raise ApiError(401, "unauthenticated", "unknown signing key")
        return self.keys[kid]


class Verifier:
    def __init__(self, keys: KeySource, *, issuer: str, audience: str, algorithms: list[str],
                 dpop: DpopChecker | None = None) -> None:
        self.keys, self.issuer, self.audience = keys, issuer, audience
        # Never `none`, never HMAC (key confusion; 11 §2).
        self.algorithms = [a for a in algorithms if a.startswith(("RS", "ES", "PS"))]
        self.dpop = dpop or DpopChecker()

    def verify(self, authorization: str | None, *, proofs: list[str] | None = None, method: str = "GET",
               uri: str = "") -> Token:
        scheme, _, raw = (authorization or "").partition(" ")
        scheme, raw = scheme.lower(), raw.strip()
        if scheme not in ("bearer", "dpop") or not raw:
            raise ApiError(401, "unauthenticated", "bearer or DPoP token required",
                           headers={"WWW-Authenticate": f'Bearer realm="fieldvoice", {CHALLENGE}'})
        claims = self.claims(raw)
        cnf = claims.get("cnf")
        bound = cnf.get("jkt") if isinstance(cnf, dict) else None
        proof = None
        if scheme == "bearer":
            if bound is not None:
                raise error("invalid_token", "a DPoP-bound token must be sent with the DPoP scheme")
        else:
            if not isinstance(bound, str):
                raise error("invalid_token", "the DPoP scheme needs a DPoP-bound token")
            proof = self.dpop.check(proofs or [], method=method, uri=uri, access_token=raw)
            if not hmac.compare_digest(proof.jkt, bound):
                raise error("invalid_token", "the DPoP proof's key is not the token's key")
        org_id, alias = organization(claims)
        roles = tuple(r for r in claims.get("realm_access", {}).get("roles", []) if r in KNOWN_ROLES)
        return Token(
            sub=claims["sub"], scopes=frozenset(str(claims.get("scope", "")).split()), org_id_claim=org_id,
            org_alias=alias, name=claims.get("name") or claims.get("preferred_username") or claims["sub"], roles=roles,
            jkt=proof.jkt if proof else None, proof=proof, exp=claims.get("exp"),
            auth_time=claims["auth_time"] if isinstance(claims.get("auth_time"), int) else None,
        )

    def claims(self, raw: str) -> dict[str, Any]:
        try:
            header = jwt.get_unverified_header(raw)
            if header.get("alg") not in self.algorithms or "jku" in header or "x5u" in header:
                raise ApiError(401, "unauthenticated", "token algorithm or header not allowed")
            key = self.keys.key_for(raw)
            # The algorithm comes from the key, never from the token alone (no RSA/EC confusion).
            if key.algorithm_name != header["alg"]:
                raise ApiError(401, "unauthenticated", "token algorithm does not match its key")
            claims = jwt.decode(
                raw, key.key, algorithms=[key.algorithm_name], audience=self.audience,
                issuer=self.issuer, options={"require": ["exp", "iat", "sub", "iss", "aud"]}, leeway=30,
            )
        except jwt.InvalidTokenError as e:
            raise ApiError(401, "unauthenticated", f"invalid token: {type(e).__name__}") from e
        return claims


def organization(claims: dict[str, Any]) -> tuple[str | None, str | None]:
    """(org id, alias) from Keycloak's `organization` claim; exactly one org per token (09 §2.1).

    Keycloak sends a list of aliases, or with "Add organization id" a map ``{alias: {"id": …}}``.
    """
    org = claims.get("organization")
    if isinstance(org, str):
        org = [org]
    if isinstance(org, list) and len(org) == 1 and isinstance(org[0], str):
        return None, org[0]
    if isinstance(org, dict) and len(org) == 1:
        alias, attrs = next(iter(org.items()))
        oid = attrs.get("id") if isinstance(attrs, dict) else None
        return (oid if isinstance(oid, str) else None), alias
    raise ApiError(403, "org_missing", "the token must carry exactly one organization")
