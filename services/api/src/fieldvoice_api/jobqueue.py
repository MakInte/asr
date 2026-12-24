"""Per-class job queues on Procrastinate (plan phase 0.2; migration 0017 explains the schema and NOTIFY).

Every queue is a class with its own workers, so a backlog in one never starves another: a storm's worth of
speech-to-text waits in `stt` while a crew alert still goes out from `safety` within a second.

  * `enqueue(conn, ...)` inserts a job in the caller's transaction: it exists if, and only if, the caller
    commits. A `key` makes it idempotent while queued (Procrastinate's queueing lock).
  * `step(conn, org_id, subject, name)` marks a step done in the caller's transaction and says whether it
    already was: a redelivered job then skips its work, and the step's effects, its mark and the next
    step's job commit together or not at all.
  * Workers poll (`listen_notify=False`): nothing NOTIFYs. The `safety` class polls every 0.2 s.

Tasks live on `tasks` (a Blueprint); `make_app` binds them to a connector. `fieldvoice-worker` runs
workers for some or all classes: `fieldvoice-worker safety,notify` on one container, the rest on another.
"""

from __future__ import annotations

import asyncio
import json
import logging
import sys
import time
from dataclasses import dataclass
from datetime import datetime
from typing import Any
from uuid import UUID

import procrastinate
from psycopg import errors

log = logging.getLogger(__name__)


@dataclass(frozen=True)
class QueueClass:
    concurrency: int
    poll_s: float


#: name → default workers and poll interval. The order is the order of urgency.
CLASSES: dict[str, QueueClass] = {
    "safety": QueueClass(4, 0.2),    # hazard fast path, crew alerts
    "notify": QueueClass(4, 0.5),    # events and messages
    "ingest": QueueClass(4, 1.0),    # upload completion, unpacking
    "geo": QueueClass(2, 1.0),       # spatial joins, coverage
    "stt": QueueClass(1, 1.0),       # speech-to-text: one GPU
    "extract": QueueClass(1, 1.0),   # the LLM: same GPU
    "export": QueueClass(2, 2.0),    # reports, PDFs, evidence packs
    "import": QueueClass(1, 2.0),    # asset and data-pack imports
    "maint": QueueClass(1, 5.0),     # pruning, anchors, retention
}

tasks = procrastinate.Blueprint()

DEFER_SQL = """
SELECT unnest(jobs.procrastinate_defer_jobs_v2(ARRAY[
  ROW(%(queue)s, %(task)s, %(priority)s, NULL, %(key)s, %(args)s::jsonb, %(at)s, NULL)::jobs.procrastinate_job_to_defer_v2
])) AS id"""


async def enqueue(conn, task: str, *, queue: str, args: dict, key: str | None = None,
                  at: datetime | None = None, priority: int = 0) -> int | None:
    """Queues `task` on class `queue` in the caller's transaction; its id, or None when `key` is already
    queued (a duplicate is not an error). `args` must be JSON: ids, never content.
    A job of lower `priority` is taken only when its queue has none of a higher one that is due."""
    if queue not in CLASSES:
        raise ValueError(f"unknown queue class {queue!r}")
    params = {"queue": queue, "task": task, "key": key, "args": json.dumps(args, default=str), "at": at,
              "priority": priority}
    if key is None:
        row = await (await conn.execute(DEFER_SQL, params)).fetchone()
    else:
        try:
            async with conn.transaction():  # a savepoint: a duplicate mustn't abort the caller's transaction
                row = await (await conn.execute(DEFER_SQL, params)).fetchone()
        except errors.UniqueViolation:
            return None
    return row["id"] if isinstance(row, dict) else row[0]


async def step(conn, org_id: UUID | str, subject: str, name: str) -> bool:
    """Marks step `name` of `subject` done in the caller's transaction. False if it was already done: the
    caller then skips the work (and the next step's job, which was queued with it)."""
    cur = await conn.execute(
        "INSERT INTO app.job_step (org_id, subject, step) VALUES (%s, %s, %s) ON CONFLICT DO NOTHING",
        (org_id, subject, name))
    return cur.rowcount == 1


@dataclass
class Resources:
    """What tasks use: the database as fv_app (tasks set their own org context) and the object store; for
    the speech pipeline, the speech engine, the extraction model and the unwrap service (hardened audio)."""
    db: Any
    store: Any
    settings: Any = None
    stt: Any = None
    extractor: Any = None
    unwrapper: Any = None
    embedder: Any = None
    citer: Any = None
    captioner: Any = None
    writer: Any = None


_resources: Resources | None = None


def bind(resources: Resources | None) -> None:
    global _resources
    _resources = resources


def resources() -> Resources:
    if _resources is None:
        raise RuntimeError("no worker resources bound: call jobqueue.bind() first")
    return _resources


#: A worker beats every 10 s (Procrastinate's default); after this long without one it is taken for dead.
STALLED_AFTER_S = 120
#: A job whose worker died this many times is failed instead, so one that kills its worker can't do so for ever.
#: High on purpose: a job also dies with a worker that something else killed. In the T8.16 load run, on a host short
#: of memory, good reports needed up to 5 attempts; failing those would have lost them.
STALLED_MAX_ATTEMPTS = 10
#: Speech pipeline tasks → their stage: a failed one fails its session, so it doesn't stay `processing`.
PIPELINE_STAGES = {"fv:transcribe": "stt", "fv:extract": "extract", "fv:reextract": "extract"}


@tasks.periodic(cron="* * * * *", periodic_id="requeue_stalled")
@tasks.task(name="requeue_stalled", queue="maint", pass_context=True)
async def requeue_stalled(context, timestamp: int) -> int:
    """Jobs a dead worker held (killed for memory, a power cut, a restart mid-job) go back to their queue.
    Without this they stay `doing` for ever and their reports never reach the map. Safe to run again: each
    job's effects commit with its `step` mark, so a job cut off half way left nothing behind."""
    manager = context.app.job_manager
    jobs = list(await manager.get_stalled_jobs(seconds_since_heartbeat=STALLED_AFTER_S))
    for job in jobs:
        if job.attempts + 1 >= STALLED_MAX_ATTEMPTS:
            log.error("job %s (%s) failed: its worker died %d times running it", job.id, job.task_name,
                      job.attempts + 1)
            await manager.finish_job(job, status=procrastinate.jobs.Status.FAILED, delete_job=False)
            stage, args = PIPELINE_STAGES.get(job.task_name), job.task_kwargs
            if stage and "org_id" in args and "session_id" in args:
                from .pipeline.jobs import _fail

                await _fail(resources().db, UUID(args["org_id"]), args["session_id"], stage, "worker",
                            f"the worker died {job.attempts + 1} times on this session", time.monotonic())
            continue
        log.warning("requeueing job %s (%s on %s): its worker stopped", job.id, job.task_name, job.queue)
        await manager.retry_job(job)
    if jobs:
        await manager.prune_stalled_workers(seconds_since_heartbeat=STALLED_AFTER_S)
    return len(jobs)


def make_app(database_url: str, **pool) -> procrastinate.App:
    from . import dataimport  # noqa: F401  # registers its tasks on `tasks`
    from .pipeline import jobs  # noqa: F401
    from . import accuracy_api, anchoring, breakglass, captions, digestdraft, embed, fastpath, linking, mutualaid, protocols, recommend, retention, scouterstate, weatherpull  # noqa: F401

    app = procrastinate.App(connector=procrastinate.PsycopgConnector(conninfo=database_url, **pool))
    app.add_tasks_from(tasks, namespace="fv")
    return app


async def run_workers(app: procrastinate.App, classes: dict[str, int] | None = None,
                      poll: dict[str, float] | None = None, wait: bool = True) -> None:
    """One Procrastinate worker per class, each with its own concurrency, in this event loop."""
    classes = classes or {name: c.concurrency for name, c in CLASSES.items()}
    await asyncio.gather(*(
        app.run_worker_async(queues=[name], concurrency=n, name=f"fv-{name}", listen_notify=False, wait=wait,
                             fetch_job_polling_interval=(poll or {}).get(name, CLASSES[name].poll_s),
                             install_signal_handlers=False)
        for name, n in classes.items()))


def parse_classes(arg: str | None) -> dict[str, int]:
    """`safety,stt=2` → {"safety": 4, "stt": 2}; empty → every class at its default."""
    if not arg:
        return {name: c.concurrency for name, c in CLASSES.items()}
    out = {}
    for part in arg.split(","):
        name, _, n = part.strip().partition("=")
        if name not in CLASSES:
            raise SystemExit(f"unknown queue class {name!r}; known: {', '.join(CLASSES)}")
        out[name] = int(n) if n else CLASSES[name].concurrency
    return out


def pipeline_resources(settings, classes: dict[str, int]) -> tuple[Any, Any, Any, Any, Any, Any, Any]:
    """The speech engine (loaded only by a worker that runs `stt`), the extractor, the unwrap service, the
    embedding model (a worker that runs `extract`, T7.25), the model that quotes procedures (T7.26), the one
    that captions photos (T7.28: the same vision model) and the one that words the digest."""
    stt = extractor = unwrapper = embedder = citer = captioner = writer = None
    if settings.pipeline and "stt" in classes:
        from .pipeline.stt import SherpaEngine

        if not settings.stt_model_dir:
            raise SystemExit("FV_PIPELINE is on but FV_STT_MODEL_DIR is not set")
        stt = SherpaEngine(settings.stt_model_dir, mode=settings.stt_mode, threads=settings.stt_threads,
                           provider=settings.stt_provider, hotwords_score=settings.stt_hotwords_score)
    if settings.pipeline and settings.llm_url and "extract" in classes:
        from .pipeline.extract import LlmExtractor

        extractor = LlmExtractor(settings.llm_url, settings.llm_model, settings.llm_timeout_s)
    if settings.unwrap_url:
        from .unwrap import HttpUnwrapper

        unwrapper = HttpUnwrapper(settings.unwrap_url, settings.unwrap_token or "")
    if settings.embed_url and "extract" in classes:
        from .embed import LlamaEmbedder

        embedder = LlamaEmbedder(settings.embed_url, settings.embed_model, settings.embed_timeout_s)
    if settings.llm_url and "extract" in classes:
        from .protocols import LlmCiter

        citer = LlmCiter(settings.llm_url, settings.llm_model, settings.llm_timeout_s)
    if settings.llm_url and "extract" in classes:
        from .captions import LlmCaptioner

        captioner = LlmCaptioner(settings.llm_url, settings.llm_model, settings.llm_timeout_s)
    if settings.llm_url and "extract" in classes:
        from .digestdraft import LlmWriter

        writer = LlmWriter(settings.llm_url, settings.llm_model, settings.llm_timeout_s)
    return stt, extractor, unwrapper, embedder, citer, captioner, writer


def main(argv: list[str] | None = None) -> int:
    """`fieldvoice-worker [CLASS[=N],...]`: run workers until SIGTERM. Settings from FV_* (as the api)."""
    import signal

    from .settings import Settings

    args = sys.argv[1:] if argv is None else argv
    classes = parse_classes(args[0] if args else None)
    logging.basicConfig(level=logging.INFO)

    async def go() -> None:
        from .db import Database
        from .main import make_store

        settings = Settings()
        app = make_app(settings.database_url)
        db = Database(settings.database_url)
        await db.open()
        bind(Resources(db, make_store(settings), settings, *pipeline_resources(settings, classes)))
        async with app.open_async():
            runner = asyncio.ensure_future(run_workers(app, classes))
            loop = asyncio.get_running_loop()
            for sig in (signal.SIGTERM, signal.SIGINT):
                loop.add_signal_handler(sig, runner.cancel)
            try:
                await runner
            except asyncio.CancelledError:
                log.info("workers stopped")
            finally:
                await db.close()

    asyncio.run(go())
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
