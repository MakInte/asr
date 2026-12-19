"""Tenant isolation through PgBouncer in transaction mode (plan phase 0.3).

In transaction mode consecutive transactions of one client can run on different server connections, and
one server connection serves many clients. The tenant context must therefore live and die with the
transaction (`set_config(..., true)`, i.e. SET LOCAL; db.py), and RLS must hold for the api's role on every
tenant table (FORCE, non-owner). With a server pool of 2 and many clients, any context that outlived its
transaction would show up as another org's rows.
"""

from __future__ import annotations

import asyncio
import random
import uuid

import psycopg
from fastapi.testclient import TestClient
from psycopg.rows import dict_row

from fieldvoice_api.auth import StaticKeySource
from fieldvoice_api.db import Database
from fieldvoice_api.events import emit
from fieldvoice_api.main import create_app
from fieldvoice_api.push import RecordingPushSender

from .conftest import Caller, jwks, make_settings


def org_ids(pg) -> dict[str, str]:
    with psycopg.connect(pg["super"]) as c:
        return {slug: str(i) for slug, i in c.execute(
            "SELECT slug, id FROM app.org WHERE slug IN ('org-a', 'org-b')").fetchall()}


def test_every_table_with_an_org_id_forces_rls(superuser):
    """A new tenant table without FORCE ROW LEVEL SECURITY fails here, not in production."""
    rows = superuser.execute(
        """SELECT n.nspname || '.' || c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
           WHERE c.relkind IN ('r', 'p') AND n.nspname = 'app'
             AND EXISTS (SELECT 1 FROM pg_attribute a WHERE a.attrelid = c.oid AND a.attname = 'org_id'
                         AND NOT a.attisdropped)
             AND NOT (c.relrowsecurity AND c.relforcerowsecurity)""").fetchall()
    assert rows == []
    owner = superuser.execute("SELECT rolbypassrls, rolsuper FROM pg_roles WHERE rolname = 'fv_app'").fetchone()
    assert owner == (False, False)


def test_no_cross_org_rows_with_pooled_connections(pg, pgbouncer):
    """40 clients over 2 server connections, interleaving org A and org B transactions through db.Database."""
    orgs = org_ids(pg)
    database = Database(pgbouncer, max_size=40)
    tag = uuid.uuid4().hex[:6]

    async def seed():
        for slug in ("org-a", "org-b"):
            async with database.tx(orgs[slug]) as conn:
                for _ in range(3):
                    await emit(conn, orgs[slug], "dashboard", "hazard_flag")

    async def one(i: int) -> list[str]:
        slug = random.choice(["org-a", "org-b", None])
        await asyncio.sleep(random.random() / 50)
        async with database.tx(orgs[slug] if slug else None, request_id=f"{tag}-{i}") as conn:
            seen = [r["org_id"] for r in await (await conn.execute("SELECT DISTINCT org_id FROM app.event")).fetchall()]
            ctx = (await (await conn.execute("SELECT current_setting('app.org_id', true) AS o")).fetchone())["o"]
            await asyncio.sleep(random.random() / 100)  # hold the server connection a little
        problems = []
        want = [orgs[slug]] if slug else []
        if [str(o) for o in seen] != want:
            problems.append(f"{i} {slug}: saw {seen}")
        if ctx != (orgs[slug] if slug else ""):
            problems.append(f"{i} {slug}: context {ctx!r}")
        return problems

    async def go():
        await database.open()
        try:
            await database.pool.wait(timeout=30)
            await seed()
            results = await asyncio.gather(*(one(i) for i in range(400)))
        finally:
            await database.close()
        return [p for r in results for p in r]

    assert asyncio.run(go()) == []


def test_a_session_level_setting_would_leak_which_is_why_the_api_never_uses_one(pg, pgbouncer):
    """The control: in transaction mode a plain SET outlives the transaction on the server connection, where
    another client can pick it up. db.py only ever sets context with is_local = true."""
    import inspect

    from fieldvoice_api import db

    assert "true)" in db.SET_CTX_SQL and "false)" not in db.SET_CTX_SQL
    assert "set_config" not in inspect.getsource(db.Database.check_runtime_role)


def test_the_api_through_pgbouncer_keeps_orgs_apart(pg, pgbouncer, store):
    app = create_app(make_settings({**pg, "app": pgbouncer}, db_pool_max=8), store=store,
                     keys=StaticKeySource(jwks()), push=RecordingPushSender())
    with TestClient(app) as client:  # the startup check (not a superuser, no BYPASSRLS, no owner) passes too
        a, b = Caller(client, "A"), Caller(client, "B")
        lon = -80.0 - random.random()
        for caller in (a, b):
            caller.enrol()
        for _ in range(6):  # past psycopg's prepare threshold: server-side prepared statements through PgBouncer
            r = client.post("/api/v1/hazard-flags", headers=a.read,
                            json={"hazard_type": "tree_on_line", "severity": "low", "confirm_new": True,
                                  "point": {"type": "Point", "coordinates": [lon, 33.0]}})
            assert r.status_code == 201, r.text
        near = {"lat": 33.0, "lon": lon, "radius_m": 1000}
        assert len(client.get("/api/v1/hazard-flags", headers=a.read, params=near).json()["flags"]) == 6
        assert client.get("/api/v1/hazard-flags", headers=b.read, params=near).json()["flags"] == []


def test_the_job_queue_works_through_pgbouncer(pg, pgbouncer):
    """Procrastinate with polling (no LISTEN, which transaction mode can't carry) runs a job end to end."""
    import procrastinate

    from fieldvoice_api.jobqueue import enqueue, run_workers

    done = []
    app = procrastinate.App(connector=procrastinate.PsycopgConnector(conninfo=pgbouncer, min_size=1, max_size=3))
    name = f"bouncer.{uuid.uuid4().hex[:8]}"

    @app.task(name=name, queue="maint")
    async def work(x: int) -> None:
        done.append(x)

    async def go():
        async with app.open_async():
            async with await psycopg.AsyncConnection.connect(pgbouncer, row_factory=dict_row) as c:
                async with c.transaction():
                    await enqueue(c, name, queue="maint", args={"x": 7})
            workers = asyncio.ensure_future(run_workers(app, {"maint": 1}, poll={"maint": 0.1}))
            for _ in range(60):
                if done:
                    break
                await asyncio.sleep(0.1)
            workers.cancel()
            try:
                await workers
            except asyncio.CancelledError:
                pass

    asyncio.run(go())
    assert done == [7]
