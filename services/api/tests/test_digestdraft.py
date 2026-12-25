"""The digest's AI wording (digestdraft.py) from asking to reading: the org setting, one call for the same digest,
reports first, and what each person may see. The model is faked; evals/digest measures the real one."""

from __future__ import annotations

import asyncio
import uuid

import psycopg
import pytest

from fieldvoice_api import admin, digestdraft, jobqueue
from fieldvoice_api.db import Database

from .conftest import ORG_CLAIMS, Caller, set_tenant
from .test_reports import conforms
from .test_situation import file


class FakeWriter:
    model = "fake-llm"

    def __init__(self, answer=None, error=False, meanwhile=None) -> None:
        self.answer, self.error, self.meanwhile, self.seen = answer, error, meanwhile, []

    async def write(self, lines):
        self.seen.append(lines)
        if self.meanwhile:
            self.meanwhile()
        if self.error:
            raise digestdraft.WriterUnavailable("down")
        return digestdraft.check(self.answer or {"sentences": [{"facts": [1], "text": lines[0]["text"]}]}, lines)


@pytest.fixture
def world(client, pg):
    slug = f"org-dig-{uuid.uuid4().hex[:8]}"
    ORG_CLAIMS["DIG"] = {slug: {"id": f"kc-{slug}"}}
    org = admin.seed_org(slug, "Org D", f"kc-{slug}", url=pg["migrate"])
    admin.require_dpop(slug, False, url=pg["migrate"])
    set_tenant(slug, pg["migrate"], {"digest_ai_draft": True})
    boss, other = (Caller(client, org="DIG", roles=("supervisor",)) for _ in range(2))
    for c in (boss, other):
        assert client.get("/api/v1/config", headers=c.read).status_code == 200
    file(client, boss)
    yield {"org": org, "slug": slug, "boss": boss, "other": other}
    del ORG_CLAIMS["DIG"]


def call(client, who, method="GET", status=200, **params) -> dict:
    r = client.request(method, "/api/v1/digest/draft", headers=who.read, params=params)
    assert r.status_code == status, r.text
    if status == 200:
        conforms(r.json(), "DigestDraft")
    return r.json()


def user_id(client, who) -> str:
    return client.get("/api/v1/me", headers=who.read).json()["user"]["id"]


def run(pg, client, world, who, writer) -> None:
    uid = user_id(client, who)

    async def go():
        db = Database(pg["app"])
        await db.open()
        jobqueue.bind(jobqueue.Resources(db, client.app.state.store, client.app.state.settings, writer=writer))
        try:
            await digestdraft.digest_draft(org_id=str(world["org"]), user_id=uid)
        finally:
            jobqueue.bind(None)
            await db.close()
    asyncio.run(go())


@pytest.fixture
def no_reports(superuser):
    """Other tests leave jobs behind that no worker takes; they would count as reports on their way."""
    superuser.execute("UPDATE jobs.procrastinate_jobs SET status = 'cancelled' WHERE status = 'todo' AND task_name = ANY(%s)",
                      (list(jobqueue.PIPELINE_STAGES),))


def test_off_unless_the_org_turns_it_on(client, pg, world):
    set_tenant(world["slug"], pg["migrate"], {"digest_ai_draft": False})
    assert call(client, world["boss"])["state"] == "off"
    assert call(client, world["boss"], "POST", 409)["code"] == "digest_draft_off"


def test_a_draft_is_written_once_for_the_same_digest_and_says_when_it_is_out_of_date(client, pg, world, no_reports, superuser):
    boss, other, writer = world["boss"], world["other"], FakeWriter()
    assert call(client, boss)["state"] == "none"
    assert call(client, boss, "POST")["state"] == "waiting"
    assert call(client, boss, "POST")["state"] == "waiting"
    job = superuser.execute("SELECT priority, queue_name FROM jobs.procrastinate_jobs WHERE task_name = 'fv:digest_draft' AND status = 'todo' "
                            "AND args->>'org_id' = %s", (str(world["org"]),)).fetchall()
    assert job == [(digestdraft.PRIORITY, "extract")], "one job, behind every report"
    run(pg, client, world, boss, writer)
    d = call(client, boss)
    assert (d["state"], d["current"], d["model"]) == ("ready", True, "fake-llm")
    assert d["sentences"] == [{"text": "1 fault is open: 1 high.", "lines": ["open.total"]}]
    assert call(client, boss, "POST") == d, "nothing changed: the same draft"
    assert call(client, boss, hours=4)["state"] == "none", "other filters"

    assert call(client, other)["state"] == "none", "each person's own"
    assert call(client, other, "POST")["sentences"] == d["sentences"], "sees the same digest: not worded again"
    assert len(writer.seen) == 1 and set(writer.seen[0][0]) == {"key", "section", "text"}

    file(client, boss, (-90.0, 41.0))
    assert (call(client, boss)["state"], call(client, boss)["current"]) == ("ready", False)
    assert call(client, boss, "POST")["state"] == "waiting"


def test_someone_who_sees_less_never_gets_the_other_draft(client, pg, world, no_reports):
    boss, other = world["boss"], world["other"]
    call(client, boss, "POST")
    run(pg, client, world, boss, FakeWriter())
    with psycopg.connect(pg["super"], autocommit=True) as su:
        ter = su.execute("INSERT INTO app.territory (org_id, name, geom) VALUES (%s, 'Far', ST_Multi(ST_MakeEnvelope(-101, 40, -99, 42, 4326))::geography) "
                         "RETURNING id", (world["org"],)).fetchone()[0]
        su.execute("INSERT INTO app.user_access (org_id, user_id, territory_ids) VALUES (%s, %s, ARRAY[%s])",
                   (world["org"], user_id(client, other), ter))
    assert call(client, other, "POST")["state"] == "waiting"
    writer = FakeWriter()
    run(pg, client, world, other, writer)
    assert writer.seen[0][0]["text"] == "No fault is open."


def test_reports_come_first_and_it_gives_up_in_the_end(client, pg, world, no_reports, superuser):
    boss, writer = world["boss"], FakeWriter()
    call(client, boss, "POST")
    superuser.execute("UPDATE jobs.procrastinate_jobs SET status = 'cancelled' WHERE task_name = 'fv:digest_draft' AND status = 'todo'")   # a worker took it
    job = superuser.execute("INSERT INTO jobs.procrastinate_jobs (queue_name, task_name, args) VALUES ('stt', 'fv:transcribe', '{}') RETURNING id").fetchone()[0]
    try:
        run(pg, client, world, boss, writer)
        assert writer.seen == [] and call(client, boss)["state"] == "waiting"
        assert superuser.execute("SELECT count(*) FROM jobs.procrastinate_jobs WHERE task_name = 'fv:digest_draft' AND status = 'todo' "
                                 "AND scheduled_at > now() AND args->>'org_id' = %s", (str(world["org"]),)).fetchone()[0] == 1
        superuser.execute("UPDATE app.digest_draft SET requested_at = now() - interval '20 minutes' WHERE org_id = %s", (world["org"],))
        run(pg, client, world, boss, writer)
        d = call(client, boss)
        assert (d["state"], d["reason"], writer.seen) == ("failed", "busy", [])
    finally:
        superuser.execute("DELETE FROM jobs.procrastinate_jobs WHERE id = %s", (job,))


@pytest.mark.parametrize("writer, reason", [
    (None, "model"), (FakeWriter(error=True), "model"),
    (FakeWriter({"sentences": [{"facts": [1], "text": "9 faults are open."}]}), "checks")])
def test_it_says_why_there_is_none_and_can_be_asked_again(client, pg, world, no_reports, writer, reason):
    call(client, world["boss"], "POST")
    run(pg, client, world, world["boss"], writer)
    d = call(client, world["boss"])
    assert (d["state"], d["reason"], d["sentences"]) == ("failed", reason, [])
    assert call(client, world["boss"], "POST")["state"] == "waiting"


def test_a_draft_asked_for_while_one_is_written_is_not_overwritten(client, pg, world, no_reports):
    boss = world["boss"]
    call(client, boss, "POST")
    run(pg, client, world, boss, FakeWriter(meanwhile=lambda: call(client, boss, "POST", hours=4)))
    assert call(client, boss, hours=4)["state"] == "waiting"
    writer = FakeWriter()
    run(pg, client, world, boss, writer)
    assert call(client, boss, hours=4)["state"] == "ready"


def test_field_workers_cannot_ask_and_old_drafts_are_deleted(client, pg, world, superuser):
    hand = Caller(client, org="DIG")
    call(client, hand, "POST", 403)
    call(client, world["boss"], "POST")
    call(client, world["other"], "POST")
    superuser.execute("UPDATE app.digest_draft SET requested_at = now() - interval '8 days' WHERE user_id = %s", (user_id(client, world["boss"]),))

    async def go():
        db = Database(pg["app"])
        await db.open()
        async with db.tx(world["org"]) as conn:
            await digestdraft.forget_old(conn, world["org"])
        await db.close()
    asyncio.run(go())
    assert (call(client, world["boss"])["state"], call(client, world["other"])["state"]) == ("none", "waiting")
