"""Per-class job queues (plan phase 0.2, jobqueue.py, migration 0017)."""

from __future__ import annotations

import asyncio
import time
import uuid

import procrastinate
import psycopg
import pytest
from psycopg.rows import dict_row

from fieldvoice_api import jobqueue
from fieldvoice_api.jobqueue import enqueue, step


def org_id(pg, slug: str = "org-a"):
    with psycopg.connect(pg["super"]) as c:
        return c.execute("SELECT id FROM app.org WHERE slug = %s", (slug,)).fetchone()[0]


async def app_conn(pg, org):
    c = await psycopg.AsyncConnection.connect(pg["app"], row_factory=dict_row)
    await c.execute("SELECT set_config('app.org_id', %s, false)", (str(org),))
    return c


def queued(pg, task: str) -> list[dict]:
    with psycopg.connect(pg["super"], row_factory=dict_row) as c:
        return c.execute("SELECT * FROM jobs.procrastinate_jobs WHERE task_name = %s ORDER BY id", (task,)).fetchall()


def test_no_trigger_on_the_queue_notifies(pg, superuser):
    """Architecture M2: no per-row NOTIFY on hot write paths. Procrastinate ships two; 0017 drops them."""
    rows = superuser.execute(
        """SELECT t.tgname, p.proname FROM pg_trigger t JOIN pg_proc p ON p.oid = t.tgfoid
           JOIN pg_class c ON c.oid = t.tgrelid
           WHERE c.relnamespace = 'jobs'::regnamespace AND NOT t.tgisinternal
             AND p.prosrc ILIKE '%%pg_notify%%'""").fetchall()
    assert rows == []
    assert superuser.execute("SELECT count(*) FROM pg_proc WHERE pronamespace = 'jobs'::regnamespace "
                             "AND prosrc ILIKE '%%pg_notify%%'").fetchone()[0] == 0


def test_a_job_exists_only_if_the_transaction_commits(pg):
    org, task = org_id(pg), f"t.{uuid.uuid4().hex[:8]}"

    async def go():
        c = await app_conn(pg, org)
        async with c:
            await c.execute("BEGIN")
            await enqueue(c, task, queue="ingest", args={"org_id": org, "subject": "x"})
            await c.execute("ROLLBACK")
            async with c.transaction():
                job = await enqueue(c, task, queue="ingest", args={"org_id": org, "subject": "y"})
        return job

    job = asyncio.run(go())
    rows = queued(pg, task)
    assert [r["id"] for r in rows] == [job] and rows[0]["args"]["subject"] == "y" and rows[0]["queue_name"] == "ingest"


def test_a_keyed_job_is_queued_once_and_the_duplicate_leaves_the_transaction_usable(pg):
    org, task = org_id(pg), f"t.{uuid.uuid4().hex[:8]}"

    async def go():
        c = await app_conn(pg, org)
        async with c, c.transaction():
            first = await enqueue(c, task, queue="stt", args={}, key=f"stt:{task}")
            second = await enqueue(c, task, queue="stt", args={}, key=f"stt:{task}")
            await c.execute("SELECT 1")  # still fine after the swallowed duplicate
        return first, second

    first, second = asyncio.run(go())
    assert first is not None and second is None and len(queued(pg, task)) == 1


def test_unknown_classes_are_refused():
    with pytest.raises(ValueError):
        asyncio.run(enqueue(None, "t", queue="fast", args={}))
    with pytest.raises(SystemExit):
        jobqueue.parse_classes("safety,warp")
    assert jobqueue.parse_classes("safety,stt=3") == {"safety": 4, "stt": 3}


def test_a_step_runs_once_and_queues_the_next_step_with_it(pg):
    """A redelivered job finds its step done and neither redoes the work nor queues the next step again."""
    org, subject, task = org_id(pg), f"ses_{uuid.uuid4().hex}", f"t.{uuid.uuid4().hex[:8]}"
    work = []

    async def run_step():
        c = await app_conn(pg, org)
        async with c, c.transaction():
            if not await step(c, org, subject, "transcribe"):
                return
            work.append(subject)
            await enqueue(c, task, queue="extract", args={"org_id": org, "subject": subject})

    async def failing_step():
        c = await app_conn(pg, org)
        async with c:
            with pytest.raises(RuntimeError):
                async with c.transaction():
                    assert await step(c, org, subject, "transcribe")
                    raise RuntimeError("the worker died mid-step")

    asyncio.run(failing_step())  # nothing of it stays
    for _ in range(3):
        asyncio.run(run_step())
    assert work == [subject] and len(queued(pg, task)) == 1


def test_an_stt_flood_never_delays_a_safety_job(pg, superuser):
    """Done-when for 0.2: with `stt` flooded, a `safety` job still runs within 1 s."""
    org = org_id(pg)
    # Other tests (and earlier runs on a reused database) leave jobs no worker here knows.
    superuser.execute("DELETE FROM jobs.procrastinate_jobs WHERE queue_name IN ('stt', 'safety')")
    ran: dict[str, float] = {}
    stt_done: list[int] = []
    app = procrastinate.App(connector=procrastinate.PsycopgConnector(conninfo=pg["app"], min_size=1, max_size=6))
    tag = uuid.uuid4().hex[:8]

    @app.task(name=f"flood.{tag}", queue="stt")
    async def slow(n: int) -> None:
        await asyncio.sleep(0.3)  # stands in for a GPU transcription
        stt_done.append(n)

    @app.task(name=f"alert.{tag}", queue="safety")
    async def alert() -> None:
        ran["safety"] = time.monotonic()

    async def go():
        async with app.open_async():
            c = await app_conn(pg, org)
            async with c, c.transaction():
                for i in range(200):
                    await enqueue(c, f"flood.{tag}", queue="stt", args={"n": i})
            workers = asyncio.ensure_future(jobqueue.run_workers(app, {"stt": 2, "safety": 1}))
            await asyncio.sleep(1.0)  # stt busy, its queue deep
            c = await app_conn(pg, org)
            async with c, c.transaction():
                await enqueue(c, f"alert.{tag}", queue="safety", args={})
            queued_at = time.monotonic()
            for _ in range(40):
                if "safety" in ran:
                    break
                await asyncio.sleep(0.05)
            workers.cancel()
            try:
                await workers
            except asyncio.CancelledError:
                pass
            return queued_at

    queued_at = asyncio.run(go())
    assert "safety" in ran, "the safety job never ran"
    latency = ran["safety"] - queued_at
    assert latency < 1.0, f"safety job waited {latency:.2f} s"
    assert 0 < len(stt_done) < 200, "stt was still busy with its backlog"
    print(f"safety latency under an stt flood: {latency * 1000:.0f} ms, stt done {len(stt_done)}/200")


def test_a_job_whose_worker_died_goes_back_to_its_queue(pg, superuser):
    """A worker killed mid-job (out of memory in the T8.16 load run) left its jobs `doing` for ever."""
    org, tag = org_id(pg), uuid.uuid4().hex[:8]
    app = procrastinate.App(connector=procrastinate.PsycopgConnector(conninfo=pg["app"], min_size=1, max_size=2))

    async def go():
        c = await app_conn(pg, org)
        async with c, c.transaction():
            dead = await enqueue(c, f"dead.{tag}", queue="stt", args={})
            alive = await enqueue(c, f"alive.{tag}", queue="stt", args={})
        old = superuser.execute("INSERT INTO jobs.procrastinate_workers (last_heartbeat) "
                                "VALUES (now() - interval '10 minutes') RETURNING id").fetchone()[0]
        new = superuser.execute("INSERT INTO jobs.procrastinate_workers (last_heartbeat) VALUES (now()) "
                                "RETURNING id").fetchone()[0]
        superuser.execute("UPDATE jobs.procrastinate_jobs SET status = 'doing', worker_id = %s WHERE id = %s", (old, dead))
        superuser.execute("UPDATE jobs.procrastinate_jobs SET status = 'doing', worker_id = %s WHERE id = %s", (new, alive))
        async with app.open_async():
            context = type("Ctx", (), {"app": app})()
            n = await jobqueue.requeue_stalled.func(context, timestamp=0)
        superuser.execute("DELETE FROM jobs.procrastinate_workers WHERE id = %s", (new,))
        return n, dead, alive

    n, dead, alive = asyncio.run(go())
    states = dict(superuser.execute("SELECT id, status FROM jobs.procrastinate_jobs WHERE id IN (%s, %s)",
                                    (dead, alive)).fetchall())
    assert n >= 1 and states == {dead: "todo", alive: "doing"}
    superuser.execute("DELETE FROM jobs.procrastinate_jobs WHERE id IN (%s, %s)", (dead, alive))


def test_a_job_that_keeps_killing_its_worker_is_failed_with_its_session(pg, superuser, monkeypatch):
    """Requeued for ever, a clip that runs the STT worker out of memory would kill every worker in turn."""
    from fieldvoice_api.pipeline import jobs as pipeline_jobs

    org, tag, sid = org_id(pg), uuid.uuid4().hex[:8], str(uuid.uuid4())
    failed: list[tuple] = []

    async def fake_fail(db, org_id, sid, stage, engine, error, started, audio_ms=None):
        failed.append((org_id, sid, stage, engine, error))

    monkeypatch.setattr(pipeline_jobs, "_fail", fake_fail)
    monkeypatch.setattr(jobqueue, "_resources", type("R", (), {"db": object()})())
    app = procrastinate.App(connector=procrastinate.PsycopgConnector(conninfo=pg["app"], min_size=1, max_size=2))

    async def go():
        c = await app_conn(pg, org)
        async with c, c.transaction():
            last = await enqueue(c, "fv:transcribe", queue="stt", args={"org_id": str(org), "session_id": sid},
                                  key=f"stt:{tag}")
            fifth = await enqueue(c, f"fifth.{tag}", queue="stt", args={})
        dead = superuser.execute("INSERT INTO jobs.procrastinate_workers (last_heartbeat) "
                                 "VALUES (now() - interval '10 minutes') RETURNING id").fetchone()[0]
        superuser.execute("UPDATE jobs.procrastinate_jobs SET status = 'doing', worker_id = %s, attempts = %s "
                          "WHERE id = %s", (dead, jobqueue.STALLED_MAX_ATTEMPTS - 1, last))
        superuser.execute("UPDATE jobs.procrastinate_jobs SET status = 'doing', worker_id = %s, attempts = 4 "
                          "WHERE id = %s", (dead, fifth))
        async with app.open_async():
            await jobqueue.requeue_stalled.func(type("Ctx", (), {"app": app})(), timestamp=0)
        return last, fifth

    last, fifth = asyncio.run(go())
    states = dict(superuser.execute("SELECT id, status FROM jobs.procrastinate_jobs WHERE id IN (%s, %s)",
                                    (last, fifth)).fetchall())
    assert states == {last: "failed", fifth: "todo"}
    assert failed == [(org, sid, "stt", "worker", "the worker died 10 times on this session")]
    superuser.execute("DELETE FROM jobs.procrastinate_jobs WHERE id IN (%s, %s)", (last, fifth))
