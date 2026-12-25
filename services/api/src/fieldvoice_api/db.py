"""Postgres access as fv_app, one transaction per unit of work with tenant context (09 §1).

`set_config(..., true)` is `SET LOCAL`: the context ends with the transaction, so a pooled
connection never carries one org's context into another request.
"""

from __future__ import annotations

import logging
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from dataclasses import dataclass
from uuid import UUID

import psycopg
from psycopg.rows import dict_row
from psycopg_pool import AsyncConnectionPool, PoolTimeout

from .problems import unavailable

# JIT off: the api's queries are short, and compiling a PostGIS query takes longer than running it. A density map
# tile took 2.3 s with JIT and 52 ms without, and the first in a session could reach statement_timeout.
SET_CTX_SQL = """SELECT set_config('app.org_id', %s, true), set_config('app.user_id', %s, true),
                        set_config('app.roles', %s, true), set_config('app.request_id', %s, true),
                        set_config('jit', 'off', true)"""


@dataclass(frozen=True)
class Principal:
    org_id: UUID
    user_id: UUID
    roles: tuple[str, ...]
    scopes: frozenset[str]
    sub: str
    jkt: str | None = None   # the DPoP key the request proved (T5.2); None for a bearer token
    gis_key_id: str | None = None   # set when the caller used a GIS key (plan 5.2, giskeys.py), not a token
    auth_time: int | None = None    # the token's auth_time: when the user last signed in (step-up)
    break_glass: str | None = None  # the break-glass grant that gave a role for this request (access.permit)
    web_key_id: str | None = None   # set when the DPoP key is a browser's web key (T7.35 B1), not a device's


class Database:
    def __init__(self, url: str, max_size: int = 10) -> None:
        self.pool = AsyncConnectionPool(url, min_size=1, max_size=max_size, open=False, timeout=10,
                                        kwargs={"row_factory": dict_row})

    async def open(self) -> None:
        await self.pool.open(wait=False)

    async def close(self) -> None:
        await self.pool.close()

    @asynccontextmanager
    async def tx(self, org_id: UUID | None = None, user_id: UUID | None = None, roles: tuple[str, ...] = (),
                 request_id: str = "") -> AsyncIterator[psycopg.AsyncConnection]:
        try:
            async with self.pool.connection() as conn:
                async with conn.transaction():
                    await conn.execute(SET_CTX_SQL, (str(org_id or ""), str(user_id or ""), ",".join(roles), request_id))
                    yield conn
        except (psycopg.OperationalError, PoolTimeout) as e:
            raise unavailable("database unavailable") from e

    def as_principal(self, p: Principal, request_id: str = ""):
        return self.tx(p.org_id, p.user_id, p.roles, request_id)

    async def check_runtime_role(self) -> None:
        """09 §7.4: refuse to run as a role that bypasses RLS."""
        async with self.tx() as conn:
            r = await (await conn.execute(
                "SELECT rolsuper, rolbypassrls FROM pg_roles WHERE rolname = current_user")).fetchone()
            owned = await (await conn.execute(
                "SELECT count(*) AS n FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                "WHERE n.nspname = 'app' AND pg_has_role(current_user, c.relowner, 'USAGE')")).fetchone()
            leakproof = await (await conn.execute(
                "SELECT proleakproof FROM pg_proc WHERE oid = 'geography_overlaps(geography, geography)'::regprocedure"
            )).fetchone()
        if r is None or r["rolsuper"] or r["rolbypassrls"] or owned["n"]:
            raise RuntimeError("the api must connect as fv_app: not a superuser, not BYPASSRLS, owning no app.* table")
        if not leakproof["proleakproof"]:
            logging.getLogger(__name__).warning(
                "geography && is not LEAKPROOF, so bbox queries can't use their spatial index under RLS: as the "
                "superuser run ALTER FUNCTION geography_overlaps(geography, geography) LEAKPROOF (sql/bootstrap.sql)")
