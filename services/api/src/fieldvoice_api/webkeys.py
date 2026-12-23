"""Web keys (Rscribe plan T7.35 B1, FUR §3.2 and §9 B1): the console's DPoP keys.

A browser makes a non-extractable P-256 key pair with WebCrypto and asks Keycloak (client `fieldvoice-web`,
Authorization Code + PKCE) for tokens bound to it. In a DPoP-only org the API then wants that key to be an
enrolled device's, and enrolment needs Android key attestation. Instead, right after signing in, the
console calls `POST /web-keys` with a proof from the new key: the key the proof shows is registered for the
signed-in user. From then on deps.resolve accepts it like a device key, but only while the user holds an
oversight role (`auth.WEB_ROLES`).

Registering:
* needs a DPoP-bound token (the key is the proof's; a bearer token has none) and a fresh sign-in
  (`deps.fresh_sign_in`), so a stolen refresh token alone can't add a key;
* is for oversight roles only, at most `MAX_LIVE_KEYS` live keys per user (a new browser or a cleared
  profile makes a new key; old ones should be revoked);
* is idempotent for a key the user already registered, and refused for a revoked key or a device's key;
* is audited (`web_key.registered`), as is revoking (`web_key.revoked`).

`GET /web-keys` lists the caller's keys (an admin: everyone's); `DELETE /web-keys/{web_key_id}` revokes one
(its owner or an admin). A revoked key stays revoked.
"""

from __future__ import annotations

from typing import Annotated, Any

from fastapi import APIRouter, Depends, Path, Request, Response
from fastapi.responses import JSONResponse
from pydantic import Field

from . import audit
from .access import allows, permit
from .auth import READ
from .db import Principal
from .deps import fresh_sign_in, require
from .faults import _Closed, parse
from .problems import ApiError, not_found
from .sessions import read_json

router = APIRouter(tags=["web"])

MAX_LIVE_KEYS = 5           # per user
KID_RE = r"^wk_[0-9a-f]{32}$"
COLUMNS = "id, user_id, jkt, label, user_agent, created_at, revoked_at, revoked_by, last_used_at"


class RegisterBody(_Closed):
    label: Annotated[str, Field(min_length=1, max_length=100)] = "Browser"


def render(row: dict[str, Any], current: str | None = None) -> dict[str, Any]:
    out = {k: row[k] for k in ("id", "jkt", "label", "user_agent", "created_at", "revoked_at", "last_used_at")}
    out["user_id"] = str(row["user_id"])
    out["revoked_by"] = str(row["revoked_by"]) if row["revoked_by"] else None
    for k in ("created_at", "revoked_at", "last_used_at"):
        out[k] = out[k].isoformat() if out[k] else None
    out["current"] = row["jkt"] == current   # the key this request was signed with
    return out


@router.post("/web-keys", operation_id="registerWebKey")
async def register_key(request: Request,
                       p: Principal = Depends(permit("web_key.register", base=require(READ, enrolment=True)))):
    if p.break_glass is not None:   # deps.resolve accepts a web key by the user's own roles only
        raise ApiError(403, "forbidden", "a break-glass role can't register a web key")
    if p.jkt is None:
        raise ApiError(400, "dpop_required", "register a web key with a DPoP-bound token and a proof from that key")
    fresh_sign_in(request, p)
    body: RegisterBody = parse(RegisterBody, await read_json(request, 4 * 1024))
    agent = (request.headers.get("user-agent") or "")[:300] or None
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        device = await (await conn.execute("SELECT 1 FROM app.device WHERE jkt = %s LIMIT 1", (p.jkt,))).fetchone()
        if device is not None:
            raise ApiError(409, "key_is_a_device", "this key belongs to an enrolled device")
        row = await (await conn.execute(f"SELECT {COLUMNS} FROM app.web_key WHERE jkt = %s", (p.jkt,))).fetchone()
        if row is not None:
            if row["user_id"] != p.user_id:
                raise ApiError(409, "key_in_use", "this key is registered to someone else")
            if row["revoked_at"] is not None:
                raise ApiError(403, "web_key_revoked", "this key was revoked; make a new one")
            return JSONResponse(render(row, p.jkt), status_code=200, headers={"Cache-Control": "no-store"})
        live = await (await conn.execute(
            "SELECT count(*) AS n FROM app.web_key WHERE user_id = %s AND revoked_at IS NULL", (p.user_id,))).fetchone()
        if live["n"] >= MAX_LIVE_KEYS:
            raise ApiError(409, "too_many_keys", f"you have {MAX_LIVE_KEYS} live web keys; revoke one first")
        row = await (await conn.execute(
            f"""INSERT INTO app.web_key (org_id, user_id, jkt, label, user_agent, last_used_at)
                VALUES (%s, %s, %s, %s, %s, now()) RETURNING {COLUMNS}""",
            (p.org_id, p.user_id, p.jkt, body.label, agent))).fetchone()
        await audit.record(conn, p.org_id, str(p.user_id), "web_key.registered", row["id"],
                           {"jkt": p.jkt, "label": body.label, "user_agent": agent}, request.state.request_id)
    return JSONResponse(render(row, p.jkt), status_code=201, headers={"Cache-Control": "no-store"})


@router.get("/web-keys", operation_id="listWebKeys")
async def list_keys(request: Request, p: Principal = Depends(permit("web_key.register"))):
    everyone = allows(p.roles, "web_key.manage_all", request.state.access.work_functions)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            f"SELECT {COLUMNS} FROM app.web_key WHERE %s OR user_id = %s ORDER BY created_at DESC, id LIMIT 1000",
            (everyone, p.user_id))).fetchall()
    return {"keys": [render(r, p.jkt) for r in rows]}


@router.delete("/web-keys/{web_key_id}", operation_id="revokeWebKey", status_code=204)
async def revoke_key(request: Request, web_key_id: Annotated[str, Path(pattern=KID_RE)],
                     p: Principal = Depends(permit("web_key.register"))):
    everyone = allows(p.roles, "web_key.manage_all", request.state.access.work_functions)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(
            "SELECT user_id, jkt, revoked_at FROM app.web_key WHERE id = %s AND (%s OR user_id = %s)",
            (web_key_id, everyone, p.user_id))).fetchone()
        if row is None:
            raise not_found("no such web key")
        if row["revoked_at"] is None:   # revoking twice is a no-op
            await conn.execute("UPDATE app.web_key SET revoked_at = now(), revoked_by = %s WHERE id = %s",
                               (p.user_id, web_key_id))
            await audit.record(conn, p.org_id, str(p.user_id), "web_key.revoked", web_key_id,
                               {"owner": str(row["user_id"]), "jkt": row["jkt"]}, request.state.request_id)
    return Response(status_code=204)
