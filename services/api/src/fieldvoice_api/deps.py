"""Request dependencies: who is calling, and which credential they used (12 R5)."""

from __future__ import annotations

import secrets
import time
from collections.abc import Callable
from uuid import UUID

from fastapi import Depends, Request

from . import audit
from .auth import KNOWN_ROLES, WEB_ROLES, Token, Verifier
from .db import Database, Principal
from .dpop import CHALLENGE, error
from .problems import ApiError
from .store import ObjectStore

WEB_KEY_USED_EVERY_S = 300   # a web key's last_used_at is updated at most this often


def db(request: Request) -> Database:
    return request.app.state.db


def store(request: Request) -> ObjectStore:
    return request.app.state.store


def request_id(request: Request) -> str:
    return request.state.request_id


def target_uri(request: Request) -> str:
    """The URI the client called, for the DPoP `htu` check: `FV_PUBLIC_URL` plus the path when the API sits
    behind a proxy or tunnel, else the URL this process saw."""
    public: str | None = request.app.state.settings.public_url
    if public:
        return public.rstrip("/") + request.url.path
    return str(request.url.replace(query="", fragment=""))


def token(request: Request) -> Token:
    verifier: Verifier = request.app.state.verifier
    return verifier.verify(request.headers.get("authorization"), proofs=request.headers.getlist("dpop"),
                           method=request.method, uri=target_uri(request))


async def resolve(database: Database, tok: Token, rid: str, *, enrolment: bool = False) -> Principal:
    """Token → (org, user). The org must exist; the user row is created on first use (09 M1).

    DPoP (T5.2): an org refuses bearer tokens unless its `settings.dpop_required` is explicitly false
    (`fieldvoice-admin require-dpop SLUG off`), so a newly seeded org is DPoP-only. A DPoP proof's `jti` is used
    once (`app.dpop_jti`, shared by every worker). Its key must be the key of a device this user enrolled
    and nobody revoked, except on enrolment itself, which checks the key it registers
    (devices.register_device).
    """
    async with database.tx(request_id=rid) as conn:
        row = await (await conn.execute("SELECT app.resolve_org(%s, %s) AS id",
                                        (tok.org_id_claim, tok.org_alias))).fetchone()
        org_id: UUID | None = row["id"]
        if org_id is None:
            raise ApiError(403, "org_missing", "unknown organization")
        await conn.execute("SELECT set_config('app.org_id', %s, true)", (str(org_id),))
        # Roles come from this token, not from the first one: a role taken away in Keycloak is gone on
        # the next call, not kept for good in app_user.
        roles = [r for r in tok.roles if r in KNOWN_ROLES] or ["field_worker"]
        user = await (await conn.execute(
            "SELECT id, roles, status FROM app.app_user WHERE kc_sub = %s", (tok.sub,))).fetchone()
        if user is not None and list(user["roles"]) != roles:
            before = list(user["roles"])
            user = await (await conn.execute(
                "UPDATE app.app_user SET roles = %s WHERE id = %s RETURNING id, roles, status",
                (roles, user["id"]))).fetchone()
            await audit.record(conn, org_id, "idp", "user.roles_changed", str(user["id"]),
                               {"from": before, "to": roles}, rid)
        if user is None:
            user = await (await conn.execute(
                """INSERT INTO app.app_user (org_id, kc_sub, display_name, roles) VALUES (%s, %s, %s, %s)
                   ON CONFLICT (org_id, kc_sub) DO UPDATE SET kc_sub = EXCLUDED.kc_sub
                   RETURNING id, roles, status""",
                (org_id, tok.sub, tok.name[:200], roles))).fetchone()
        if user["status"] != "active":
            raise ApiError(403, "forbidden", "user disabled")
        ended = await (await conn.execute(   # a storm guest's access ends for every call, not only permit()'s
            "SELECT expires_at <= now() AS ended FROM app.user_access WHERE user_id = %s", (user["id"],))).fetchone()
        if ended is not None and ended["ended"]:
            raise ApiError(403, "access_expired", "this account's access has ended")
        if tok.jkt is None:
            org = await (await conn.execute("SELECT settings FROM app.org WHERE id = %s", (org_id,))).fetchone()
            if org is not None and org["settings"].get("dpop_required") is not False:
                raise ApiError(401, "dpop_required", "this organization requires DPoP-bound tokens",
                               headers={"WWW-Authenticate": f'{CHALLENGE}, error="invalid_token"'})
        else:
            await use_jti(conn, org_id, tok)
        web_key_id = None
        if tok.jkt is not None and not enrolment:
            # A revoked key stays revoked: enrolling it again under a new install doesn't bring it back.
            device = await (await conn.execute(
                """SELECT bool_or(revoked_at IS NOT NULL) AS revoked,
                          bool_or(user_id = %s AND revoked_at IS NULL) AS live
                   FROM app.device WHERE jkt = %s""", (user["id"], tok.jkt))).fetchone()
            if device["revoked"]:
                from .revocation import revoked, wipe_order   # revocation imports this module
                raise revoked("the device holding this DPoP key was revoked", await wipe_order(conn, jkt=tok.jkt))
            if not device["live"]:
                web_key_id = await web_key(conn, user, tok.jkt)
    return Principal(org_id=org_id, user_id=user["id"], roles=tuple(user["roles"]), scopes=tok.scopes, sub=tok.sub,
                     jkt=tok.jkt, auth_time=tok.auth_time, web_key_id=web_key_id)


async def web_key(conn, user: dict, jkt: str) -> str:
    """No device holds this DPoP key: a browser key the user registered (T7.35 B1, webkeys.py) may.
    Only while the user holds an oversight role: a supervisor made a field worker loses the console at once,
    though the key stays theirs. `last_used_at` is updated at most every few minutes."""
    row = await (await conn.execute(
        """SELECT id, user_id, revoked_at IS NOT NULL AS revoked,
                  extract(epoch FROM now() - last_used_at) AS idle_s
           FROM app.web_key WHERE jkt = %s""", (jkt,))).fetchone()
    if row is None or row["user_id"] != user["id"]:
        raise ApiError(403, "device_key_unknown", "no device of this user is enrolled with this DPoP key")
    if row["revoked"]:
        raise ApiError(403, "web_key_revoked", "this browser's key was revoked; sign in again")
    if not WEB_ROLES & set(user["roles"]):
        raise ApiError(403, "web_key_role", "the console is for supervisors, admins and auditors")
    if row["idle_s"] is None or row["idle_s"] >= WEB_KEY_USED_EVERY_S:
        await conn.execute("UPDATE app.web_key SET last_used_at = now() WHERE id = %s", (row["id"],))
    return row["id"]


async def use_jti(conn, org_id: UUID, tok: Token) -> None:
    """Records the proof's `jti` for its whole `iat` window; a second use is a replay (RFC 9449 §11.1)."""
    p = tok.proof
    assert p is not None
    cur = await conn.execute(
        """INSERT INTO app.dpop_jti (org_id, jkt, jti, expires_at)
           VALUES (%s, %s, %s, now() + make_interval(secs => %s)) ON CONFLICT DO NOTHING""",
        (org_id, p.jkt, p.jti, p.replay_ttl_s))
    if cur.rowcount != 1:
        raise error("invalid_dpop_proof", "DPoP proof replayed")
    if secrets.randbelow(64) == 0:  # prune now and then; the primary key keeps lookups cheap meanwhile
        await conn.execute("DELETE FROM app.dpop_jti WHERE expires_at < now() - interval '1 minute'")


def require(*accepted: str, enrolment: bool = False) -> Callable:
    """A route's accepted scopes, as in its OpenAPI `security`. The upload-only token on a read route → 403.
    `enrolment`: the route registers the DPoP key, so it can't require it to be registered already."""

    async def dep(request: Request, tok: Token = Depends(token)) -> Principal:
        if not tok.scopes & set(accepted):
            raise ApiError(403, "forbidden", f"this operation needs scope {' or '.join(accepted)}")
        return await resolve(request.app.state.db, tok, request.state.request_id, enrolment=enrolment)

    dep.accepted_scopes = frozenset(accepted)  # type: ignore[attr-defined]
    return dep


def fresh_sign_in(request: Request, p: Principal) -> None:
    """Step-up (plan 5.5, RFC 9470): the user signed in within `step_up_max_age_s`, by the token's
    `auth_time`. A token without one, or an older sign-in, gets 401 `insufficient_user_authentication` with
    the `max_age` the client passes to Keycloak (`prompt=login&max_age=…`) to sign in again."""
    max_age = request.app.state.settings.step_up_max_age_s
    if p.auth_time is not None and time.time() - p.auth_time <= max_age:
        return
    raise ApiError(401, "step_up_required", f"sign in again (within {max_age} s) to do this",
                   headers={"WWW-Authenticate": f'Bearer realm="fieldvoice", error="insufficient_user_authentication", '
                                                f'error_description="a recent sign-in is required", max_age={max_age}'})
