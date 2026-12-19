"""GIS keys (plan 5.2): read-only credentials for ArcGIS Pro and Enterprise on the utility's own network.

Desktop GIS can't sign DPoP proofs, so the OGC API Features routes (ogc.py) take a key as well as the
normal token. A key:

* is `fvk_<org id, 32 hex>_<secret>`: the org part says which tenant to look in, under RLS, before the
  key is known. Only its SHA-256 is stored; the key itself is shown once, when it is made.
* is sent as HTTP Basic (the key as the password, any user name, as ArcGIS asks for it) or as
  `Authorization: Bearer fvk_...`.
* reads what its user may read: their roles as of their last sign-in, their territories (RLS), and only
  while they are active and their access hasn't ended. It works on OGC routes only (GET), nowhere else.
* ends by itself (`expires_in_days`, at most 365) and can be revoked by its owner or an admin.

`POST/GET /gis-keys`, `DELETE /gis-keys/{key_id}`: making, listing and revoking keys needs a normal
token; a key can't make another key. Making, revoking and using a key are audited (use at most hourly
per key).
"""

from __future__ import annotations

import base64
import binascii
import hashlib
import secrets
from collections.abc import Callable
from typing import Annotated, Any
from uuid import UUID

from fastapi import APIRouter, Depends, Path, Request, Response
from fastapi.responses import JSONResponse
from pydantic import Field

from . import audit
from .access import allows, permit
from .auth import READ
from .db import Database, Principal
from .deps import require, token
from .dpop import CHALLENGE
from .faults import _Closed, parse
from .problems import ApiError, not_found
from .sessions import read_json

router = APIRouter(tags=["gis"])

PREFIX = "fvk_"
REALM = "Birdseye GIS"
MAX_LIVE_KEYS = 10          # per user
USED_EVERY_S = 300          # last_used_at is updated at most this often
AUDIT_USE_EVERY_S = 3600    # and a use audited at most this often, per key
KID_RE = r"^gk_[0-9a-f]{32}$"
COLUMNS = "id, user_id, name, prefix, created_at, expires_at, revoked_at, revoked_by, last_used_at"


class CreateBody(_Closed):
    name: Annotated[str, Field(min_length=1, max_length=100)]
    expires_in_days: Annotated[int, Field(ge=1, le=365)] = 90


def make_key(org_id: UUID) -> str:
    return f"{PREFIX}{org_id.hex}_{secrets.token_urlsafe(32)}"


def key_hash(key: str) -> bytes:
    return hashlib.sha256(key.encode()).digest()


def shown_prefix(key: str) -> str:
    """Enough of the key to tell keys apart in a list, not enough to use: the org part and 6 characters."""
    return key[: len(PREFIX) + 32 + 1 + 6]


def key_from(authorization: str | None) -> str | None:
    """The GIS key in an Authorization header, or None if it holds something else (a token, or nothing)."""
    scheme, _, raw = (authorization or "").partition(" ")
    scheme, raw = scheme.lower(), raw.strip()
    if scheme == "bearer" and raw.startswith(PREFIX):
        return raw
    if scheme != "basic":
        return None
    try:
        user, _, password = base64.b64decode(raw, validate=True).decode().partition(":")
    except (binascii.Error, UnicodeDecodeError):
        raise unauthenticated("malformed Basic credentials") from None
    for part in (password, user):   # the key as the password, or as the user name with no password
        if part.startswith(PREFIX):
            return part
    raise unauthenticated("Basic credentials hold no GIS key")


def unauthenticated(detail: str) -> ApiError:
    return ApiError(401, "unauthenticated", detail, headers={
        "WWW-Authenticate": f'Basic realm="{REALM}", charset="UTF-8", Bearer realm="fieldvoice", {CHALLENGE}'})


def org_of(key: str) -> UUID:
    try:
        org_hex, _, secret = key[len(PREFIX):].partition("_")
        if len(org_hex) != 32 or not secret:
            raise ValueError(org_hex)
        return UUID(hex=org_hex)
    except ValueError:
        raise unauthenticated("not a GIS key") from None


async def resolve_key(database: Database, key: str, rid: str) -> Principal:
    org_id = org_of(key)
    async with database.tx(org_id=org_id, request_id=rid) as conn:
        row = await (await conn.execute(
            """SELECT k.id, k.user_id, k.revoked_at IS NOT NULL AS revoked, k.expires_at <= now() AS expired,
                      extract(epoch FROM now() - k.last_used_at) AS idle_s,
                      u.roles, u.status, u.kc_sub, coalesce(ua.expires_at <= now(), false) AS access_ended
               FROM app.gis_key k JOIN app.app_user u ON u.id = k.user_id
               LEFT JOIN app.user_access ua ON ua.user_id = k.user_id
               WHERE k.key_hash = %s""", (key_hash(key),))).fetchone()
        if row is None:
            raise unauthenticated("unknown GIS key")
        if row["revoked"]:
            raise unauthenticated("this GIS key was revoked")
        if row["expired"]:
            raise unauthenticated("this GIS key has expired; make a new one")
        if row["status"] != "active":
            raise ApiError(403, "forbidden", "user disabled")
        if row["access_ended"]:
            raise ApiError(403, "access_expired", "this account's access has ended")
        idle = row["idle_s"]
        if idle is None or idle >= USED_EVERY_S:
            await conn.execute("UPDATE app.gis_key SET last_used_at = now() WHERE id = %s", (row["id"],))
        if idle is None or idle >= AUDIT_USE_EVERY_S:
            await audit.record(conn, org_id, str(row["user_id"]), "gis_key.used", row["id"],
                               {"first_use": idle is None}, rid)
    return Principal(org_id=org_id, user_id=row["user_id"], roles=tuple(row["roles"]), scopes=frozenset({READ}),
                     sub=row["kc_sub"], gis_key_id=row["id"])


def gis_or_token() -> Callable:
    """The OGC routes' credential: a GIS key (Basic or Bearer), else a normal token with scope `read`."""
    oidc = require(READ)

    async def dep(request: Request) -> Principal:
        authorization = request.headers.get("authorization")
        if not authorization:
            raise unauthenticated("a GIS key or a token is required")
        key = key_from(authorization)
        if key is None:
            return await oidc(request, token(request))
        if request.method not in ("GET", "HEAD"):
            raise ApiError(403, "forbidden", "a GIS key only reads")
        return await resolve_key(request.app.state.db, key, request.state.request_id)

    dep.accepted_scopes = oidc.accepted_scopes  # type: ignore[attr-defined]  # test_contract reads it
    return dep


def render(row: dict[str, Any]) -> dict[str, Any]:
    out = {k: row[k] for k in ("id", "name", "prefix", "created_at", "expires_at", "revoked_at", "last_used_at")}
    out["user_id"] = str(row["user_id"])
    out["revoked_by"] = str(row["revoked_by"]) if row["revoked_by"] else None
    for k in ("created_at", "expires_at", "revoked_at", "last_used_at"):
        out[k] = out[k].isoformat() if out[k] else None
    return out


@router.post("/gis-keys", operation_id="createGisKey")
async def create_key(request: Request, p: Principal = Depends(permit("gis_key.manage"))):
    body: CreateBody = parse(CreateBody, await read_json(request, 4 * 1024))
    key = make_key(p.org_id)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        live = await (await conn.execute(
            "SELECT count(*) AS n FROM app.gis_key WHERE user_id = %s AND revoked_at IS NULL AND expires_at > now()",
            (p.user_id,))).fetchone()
        if live["n"] >= MAX_LIVE_KEYS:
            raise ApiError(409, "too_many_keys", f"you have {MAX_LIVE_KEYS} live GIS keys; revoke one first")
        row = await (await conn.execute(
            f"""INSERT INTO app.gis_key (org_id, user_id, name, key_hash, prefix, expires_at)
                VALUES (%s, %s, %s, %s, %s, now() + make_interval(days => %s)) RETURNING {COLUMNS}""",
            (p.org_id, p.user_id, body.name, key_hash(key), shown_prefix(key), body.expires_in_days))).fetchone()
        await audit.record(conn, p.org_id, str(p.user_id), "gis_key.created", row["id"],
                           {"name": body.name, "expires_at": row["expires_at"].isoformat()}, request.state.request_id)
    return JSONResponse({**render(row), "key": key}, status_code=201, headers={"Cache-Control": "no-store"})


@router.get("/gis-keys", operation_id="listGisKeys")
async def list_keys(request: Request, p: Principal = Depends(permit("gis_key.manage"))):
    everyone = allows(p.roles, "gis_key.manage_all", request.state.access.work_functions)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            f"SELECT {COLUMNS} FROM app.gis_key WHERE %s OR user_id = %s ORDER BY created_at DESC, id LIMIT 1000",
            (everyone, p.user_id))).fetchall()
    return {"keys": [render(r) for r in rows]}


@router.delete("/gis-keys/{key_id}", operation_id="revokeGisKey", status_code=204)
async def revoke_key(request: Request, key_id: Annotated[str, Path(pattern=KID_RE)],
                     p: Principal = Depends(permit("gis_key.manage"))):
    everyone = allows(p.roles, "gis_key.manage_all", request.state.access.work_functions)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(
            "SELECT user_id, revoked_at FROM app.gis_key WHERE id = %s AND (%s OR user_id = %s)",
            (key_id, everyone, p.user_id))).fetchone()
        if row is None:
            raise not_found("no such GIS key")
        if row["revoked_at"] is None:   # revoking twice is a no-op
            await conn.execute("UPDATE app.gis_key SET revoked_at = now(), revoked_by = %s WHERE id = %s",
                               (p.user_id, key_id))
            await audit.record(conn, p.org_id, str(p.user_id), "gis_key.revoked", key_id,
                               {"owner": str(row["user_id"])}, request.state.request_id)
    return Response(status_code=204)
