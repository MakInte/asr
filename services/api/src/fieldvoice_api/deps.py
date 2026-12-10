"""Request dependencies: who is calling, and which credential they used (12 R5)."""

from __future__ import annotations

from collections.abc import Callable
from uuid import UUID

from fastapi import Depends, Request

from .auth import KNOWN_ROLES, Token, Verifier
from .db import Database, Principal
from .problems import ApiError
from .store import ObjectStore


def db(request: Request) -> Database:
    return request.app.state.db


def store(request: Request) -> ObjectStore:
    return request.app.state.store


def request_id(request: Request) -> str:
    return request.state.request_id


def token(request: Request) -> Token:
    verifier: Verifier = request.app.state.verifier
    return verifier.verify(request.headers.get("authorization"))


async def resolve(database: Database, tok: Token, rid: str) -> Principal:
    """Token → (org, user). The org must exist; the user row is created on first use (09 M1)."""
    async with database.tx(request_id=rid) as conn:
        row = await (await conn.execute("SELECT app.resolve_org(%s, %s) AS id",
                                        (tok.org_id_claim, tok.org_alias))).fetchone()
        org_id: UUID | None = row["id"]
        if org_id is None:
            raise ApiError(403, "org_missing", "unknown organization")
        await conn.execute("SELECT set_config('app.org_id', %s, true)", (str(org_id),))
        user = await (await conn.execute(
            "SELECT id, roles, status FROM app.app_user WHERE kc_sub = %s", (tok.sub,))).fetchone()
        if user is None:
            roles = [r for r in tok.roles if r in KNOWN_ROLES] or ["field_worker"]
            user = await (await conn.execute(
                """INSERT INTO app.app_user (org_id, kc_sub, display_name, roles) VALUES (%s, %s, %s, %s)
                   ON CONFLICT (org_id, kc_sub) DO UPDATE SET kc_sub = EXCLUDED.kc_sub
                   RETURNING id, roles, status""",
                (org_id, tok.sub, tok.name[:200], roles))).fetchone()
        if user["status"] != "active":
            raise ApiError(403, "forbidden", "user disabled")
    return Principal(org_id=org_id, user_id=user["id"], roles=tuple(user["roles"]), scopes=tok.scopes, sub=tok.sub)


def require(*accepted: str) -> Callable:
    """A route's accepted scopes, as in its OpenAPI `security`. The upload-only token on a read route → 403."""

    async def dep(request: Request, tok: Token = Depends(token)) -> Principal:
        if not tok.scopes & set(accepted):
            raise ApiError(403, "forbidden", f"this operation needs scope {' or '.join(accepted)}")
        return await resolve(request.app.state.db, tok, request.state.request_id)

    dep.accepted_scopes = frozenset(accepted)  # type: ignore[attr-defined]
    return dep
