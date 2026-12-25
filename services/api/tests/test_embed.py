"""Embeddings (Rscribe plan T7.25; embed.py): the model client, the `fv:embed` job, pgvector reads, `reembed`.

The model is faked here: `HashEmbedder` gives each text a fixed unit vector from its words, so two texts that
share words are similar. The real model's figures are in evals/embed (fieldvoice-embed-eval).
"""

from __future__ import annotations

import asyncio
import hashlib
import json
import math
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer

import pytest

from fieldvoice_api import admin, embed, jobqueue
from fieldvoice_api.db import Database
from fieldvoice_api.store import MemoryStore

from .conftest import Caller
from .test_reports import revise, stub_report


class HashEmbedder:
    model = "hash-test"

    def __init__(self) -> None:
        self.calls: list[list[str]] = []

    async def embed(self, texts):
        self.calls.append(list(texts))
        out = []
        for t in texts:
            v = [0.0] * embed.DIM
            for w in t.lower().replace(".", " ").split():
                v[int.from_bytes(hashlib.sha256(w.encode()).digest()[:4], "big") % embed.DIM] += 1.0
            out.append(embed.fit(v))
        return out


# ---- no database ------------------------------------------------------------------------------


def test_fit_cuts_to_1024_and_normalises():
    v = embed.fit([3.0, 4.0] + [0.0] * 2558)            # a 4B model's 2560
    assert len(v) == 1024 and v[:2] == [0.6, 0.8]
    with pytest.raises(embed.EmbedderUnavailable, match="512 dimensions"):
        embed.fit([1.0] * 512)
    with pytest.raises(embed.EmbedderUnavailable, match="zero"):
        embed.fit([0.0] * 1024)


def test_report_text_and_query_format():
    assert embed.report_text({"title": "Tree on lines", "fields": {"summary": "Oak limb on the primary."}}) \
        == "Tree on lines. Oak limb on the primary."
    assert embed.report_text({"title": "Wire down", "fields": {"summary": "Wire down on Elm."}}) == "Wire down on Elm."
    assert embed.report_text({"title": "", "fields": {}}) == ""
    assert embed.query_text("protocol", "wire down").startswith("Instruct: Given a utility field report")
    assert embed.query_text("protocol", "wire down").endswith("\nQuery: wire down")
    v = embed.fit([1.0, 2.0] + [0.5] * 1022)
    assert max(abs(a - b) for a, b in zip(embed.parse(embed.literal(v)), v, strict=True)) < 1e-6


class _Fake(BaseHTTPRequestHandler):
    seen: list[dict] = []
    dim = 2560

    def do_POST(self):  # noqa: N802
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        _Fake.seen.append({"path": self.path, **body})
        data = [{"index": i, "embedding": [float(i + 1)] + [0.0] * (self.dim - 1)} for i in range(len(body["input"]))]
        out = json.dumps({"data": list(reversed(data)), "model": body["model"]}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(out)))
        self.end_headers()
        self.wfile.write(out)

    def log_message(self, *a):
        pass


def test_llama_embedder_orders_fits_and_reports_a_dead_server():
    srv = HTTPServer(("127.0.0.1", 0), _Fake)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    try:
        e = embed.LlamaEmbedder(f"http://127.0.0.1:{srv.server_port}/v1/", "qwen3-embedding-0.6b")
        a, b = asyncio.run(e.embed(["one", "two"]))
        assert _Fake.seen[-1] == {"path": "/v1/embeddings", "model": "qwen3-embedding-0.6b",
                                  "input": ["one", "two"], "encoding_format": "float"}
        assert len(a) == len(b) == 1024 and a[0] == b[0] == 1.0      # index order, cut and normalised
    finally:
        srv.shutdown()
    with pytest.raises(embed.EmbedderUnavailable):
        asyncio.run(embed.LlamaEmbedder(f"http://127.0.0.1:{srv.server_port}/v1", "m", timeout_s=1).embed(["x"]))


# ---- the job and the reads ----------------------------------------------------------------------


@pytest.fixture
def worker(pg):
    """Runs a coroutine with the job resources bound: the app database and the hash embedder."""
    fake = HashEmbedder()

    def go(coro_fn):
        async def inner():
            db = Database(pg["app"])
            await db.open()
            jobqueue.bind(jobqueue.Resources(db, MemoryStore(), None, embedder=fake))
            try:
                return await coro_fn(db)
            finally:
                jobqueue.bind(None)
                await db.close()
        return asyncio.run(inner())
    go.fake = fake
    return go


def queued(superuser, rid: str) -> int:
    return superuser.execute("SELECT count(*) FROM jobs.procrastinate_jobs WHERE task_name = 'fv:embed' "
                             "AND args->>'owner_id' = %s AND status = 'todo'", (rid,)).fetchone()[0]


def drop_jobs(superuser, rid: str) -> None:
    superuser.execute("DELETE FROM jobs.procrastinate_jobs WHERE task_name = 'fv:embed' AND args->>'owner_id' = %s",
                      (rid,))


def test_a_new_report_is_embedded_once_and_again_when_its_words_change(stub_client, pg, superuser, worker):
    w = Caller(stub_client)
    _, rpt = stub_report(w, "hazard-pin")
    org = superuser.execute("SELECT org_id FROM app.report WHERE id = %s", (rpt["id"],)).fetchone()[0]
    assert queued(superuser, rpt["id"]) == 1                   # create_result queued it
    drop_jobs(superuser, rpt["id"])

    run = lambda: worker(lambda db: embed.embed(org_id=str(org), kind="report", owner_id=rpt["id"]))  # noqa: E731
    run()
    assert worker.fake.calls == [["Tree on lines"]]
    row = superuser.execute("SELECT model, dim, vector_dims(vec), round(vector_norm(vec)::numeric, 4), content_sha256 "
                            "FROM app.text_embedding WHERE owner_id = %s", (rpt["id"],)).fetchone()
    assert row[:4] == ("hash-test", 1024, 1024, 1) and bytes(row[4]) == hashlib.sha256(b"Tree on lines").digest()
    run()
    assert len(worker.fake.calls) == 1                         # same text, same model: not again

    r = revise(w, rpt["id"], rpt["version"], {"op": "set_field", "path": "/title", "value": "Oak on the primary"})
    assert r.status_code in (200, 202), r.text
    assert queued(superuser, rpt["id"]) == 1                   # the title changed
    r = revise(w, rpt["id"], r.json()["version"], {"op": "set_field", "path": "/fields/asset_id", "value": "P-20931"})
    assert r.status_code in (200, 202), r.text
    assert queued(superuser, rpt["id"]) == 1                   # an asset id isn't in the text: no second job
    run()
    assert worker.fake.calls[-1] == ["Oak on the primary"]
    assert superuser.execute("SELECT count(*) FROM app.text_embedding WHERE owner_id = %s",
                             (rpt["id"],)).fetchone()[0] == 1


def test_without_a_model_the_job_does_nothing(stub_client, pg, superuser):
    _, rpt = stub_report(Caller(stub_client), "hazard-pin")
    org = superuser.execute("SELECT org_id FROM app.report WHERE id = %s", (rpt["id"],)).fetchone()[0]

    async def go():
        db = Database(pg["app"])
        await db.open()
        jobqueue.bind(jobqueue.Resources(db, MemoryStore()))
        try:
            await embed.embed(org_id=str(org), kind="report", owner_id=rpt["id"])
        finally:
            jobqueue.bind(None)
            await db.close()
    asyncio.run(go())
    assert superuser.execute("SELECT count(*) FROM app.text_embedding WHERE owner_id = %s",
                             (rpt["id"],)).fetchone()[0] == 0


def test_similarity_and_nearest_stay_in_the_org_and_the_model(stub_client, pg, superuser, worker):
    a = Caller(stub_client, org="A")
    b = Caller(stub_client, org="B")
    texts = {"oak": "Oak limb on the primary at Elm", "oak2": "Oak limb on the primary near Elm",
             "tx": "Transformer leaking oil behind the school"}
    ids = {}
    for k, t in texts.items():
        _, r = stub_report(a, "hazard-pin")
        superuser.execute("UPDATE app.report SET body = jsonb_set(body, '{title}', to_jsonb(%s::text)) WHERE id = %s",
                          (t, r["id"]))
        ids[k] = r["id"]
    _, other = stub_report(b, "hazard-pin")                    # org B, same words as "oak"
    superuser.execute("UPDATE app.report SET body = jsonb_set(body, '{title}', to_jsonb(%s::text)) WHERE id = %s",
                      (texts["oak"], other["id"]))
    orgs = dict(superuser.execute("SELECT id, org_id FROM app.report WHERE id = ANY(%s)",
                                  ([*ids.values(), other["id"]],)).fetchall())
    for rid in [*ids.values(), other["id"]]:
        worker(lambda db, rid=rid: embed.embed(org_id=str(orgs[rid]), kind="report", owner_id=rid))
    superuser.execute("INSERT INTO app.text_embedding (org_id, owner_kind, owner_id, model, dim, vec, content_sha256) "
                      "SELECT org_id, owner_kind, owner_id, 'other-model', dim, vec, content_sha256 "
                      "FROM app.text_embedding WHERE owner_id = %s", (ids["oak2"],))

    async def reads(db):
        async with db.tx(orgs[ids["oak"]]) as conn:
            sims = await embed.similarity(conn, "report", ids["oak"], [*ids.values(), other["id"]])
            mine = await embed.vector_of(conn, "report", ids["oak"], "hash-test")
            near = await embed.nearest(conn, "report", mine, "hash-test", k=10)
            return sims, near
    sims, near = worker(reads)
    assert set(sims) == {ids["oak2"], ids["tx"]}                # itself and org B's are not there
    assert sims[ids["oak2"]] > 0.6 > sims[ids["tx"]]
    got = [rid for rid, _ in near]
    assert got[0] == ids["oak"] and got[1] == ids["oak2"] and other["id"] not in got
    assert len(got) == len(set(got))                            # one model's rows only


def test_reembed_queues_what_the_current_model_lacks_and_prunes_the_rest(stub_client, pg, superuser, worker):
    _, rpt = stub_report(Caller(stub_client), "hazard-pin")
    org = superuser.execute("SELECT org_id FROM app.report WHERE id = %s", (rpt["id"],)).fetchone()[0]
    worker(lambda db: embed.embed(org_id=str(org), kind="report", owner_id=rpt["id"]))
    drop_jobs(superuser, rpt["id"])

    def reembed(model: str, **kw) -> dict:
        superuser.execute("DELETE FROM jobs.procrastinate_jobs WHERE task_name = 'fv:reembed'")
        out = admin.reembed("org-a", model=model, url=pg["migrate"], **kw)
        args = superuser.execute("SELECT args FROM jobs.procrastinate_jobs WHERE task_name = 'fv:reembed'").fetchall()
        assert [a[0] for a in args] == [{"org_id": str(org), "model": model}] and out["orgs_queued"] == 1
        worker(lambda db: embed.reembed(org_id=str(org), model=model))
        return out

    reembed("hash-test")
    assert queued(superuser, rpt["id"]) == 0                   # it has this model's vector
    reembed("next-model")
    assert queued(superuser, rpt["id"]) == 1
    reembed("next-model")
    assert queued(superuser, rpt["id"]) == 1                   # already queued: not twice
    assert reembed("next-model", prune=True)["pruned"] >= 1
    assert superuser.execute("SELECT count(*) FROM app.text_embedding WHERE owner_id = %s",
                             (rpt["id"],)).fetchone()[0] == 0
    drop_jobs(superuser, rpt["id"])
    with pytest.raises(SystemExit, match="no org"):
        admin.reembed("org-nope", url=pg["migrate"])


def test_an_embedded_report_relinks_its_fault_and_linking_reads_the_similarity(stub_client, pg, superuser, worker):
    from .test_linking import report_fault, run

    w = Caller(stub_client)
    first = report_fault(w, superuser, "wire_down", 0.3)           # far from test_linking's spot
    again = report_fault(w, superuser, "wire_down", 0.3002)        # ~15 m
    reports = dict(superuser.execute("SELECT id, report_id FROM app.hazard_flag WHERE id = ANY(%s)",
                                     ([first, again],)).fetchall())
    org = superuser.execute("SELECT org_id FROM app.hazard_flag WHERE id = %s", (first,)).fetchone()[0]
    superuser.execute("DELETE FROM app.fault_link WHERE a = ANY(%s) OR b = ANY(%s)", ([first, again],) * 2)
    superuser.execute("DELETE FROM jobs.procrastinate_jobs WHERE task_name = 'fv:link' AND args->>'flag_id' = %s",
                      (again,))
    for fid in (first, again):
        worker(lambda db, fid=fid: embed.embed(org_id=str(org), kind="report", owner_id=reports[fid]))
    assert superuser.execute("SELECT count(*) FROM jobs.procrastinate_jobs WHERE task_name = 'fv:link' "
                             "AND args->>'flag_id' = %s AND status = 'todo'", (again,)).fetchone()[0] == 1
    run(pg, superuser, again)
    reasons = superuser.execute("SELECT reasons FROM app.fault_link WHERE a = ANY(%s) AND b = ANY(%s) "
                                "AND created_by IS NULL", ([first, again],) * 2).fetchone()[0]
    assert "similar descriptions" in reasons                       # the same words: cosine 1
