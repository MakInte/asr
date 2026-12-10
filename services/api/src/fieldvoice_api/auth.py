"""Bearer-token verification against the Keycloak realm's JWKS (09 §2.1, 11 §3.3, 12 R5).

Two credentials reach the API: the user's normal token (scope `read`) and the upload-only token
(scope `upload`). Each route says which scopes it accepts; anything else is 403 `forbidden`.
The token's organization claim only *selects* an org; the org must exist in our DB (11 §3.1).
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any, Protocol

import jwt
from jwt import PyJWK, PyJWKClient, PyJWKClientConnectionError, PyJWKSet

from .problems import ApiError, unavailable

READ = "read"
UPLOAD = "upload"
KNOWN_ROLES = ("field_worker", "supervisor", "admin", "auditor")


@dataclass(frozen=True)
class Token:
    sub: str
    scopes: frozenset[str]
    org_id_claim: str | None     # Keycloak organization id ("Add organization id" mapper on)
    org_alias: str | None        # organization alias
    name: str
    roles: tuple[str, ...]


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
    def __init__(self, keys: KeySource, *, issuer: str, audience: str, algorithms: list[str]) -> None:
        self.keys, self.issuer, self.audience = keys, issuer, audience
        # Never `none`, never HMAC (key confusion; 11 §2).
        self.algorithms = [a for a in algorithms if a.startswith(("RS", "ES", "PS"))]

    def verify(self, authorization: str | None) -> Token:
        if not authorization or not authorization.lower().startswith("bearer "):
            raise ApiError(401, "unauthenticated", "bearer token required")
        raw = authorization[7:].strip()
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
        org_id, alias = organization(claims)
        roles = tuple(r for r in claims.get("realm_access", {}).get("roles", []) if r in KNOWN_ROLES)
        return Token(
            sub=claims["sub"], scopes=frozenset(str(claims.get("scope", "")).split()), org_id_claim=org_id,
            org_alias=alias, name=claims.get("name") or claims.get("preferred_username") or claims["sub"], roles=roles,
        )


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
