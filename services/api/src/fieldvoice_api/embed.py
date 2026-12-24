"""Text embeddings (Rscribe plan T7.25): the `fv:embed` job and what reads `app.text_embedding`.

The model is Qwen3-Embedding-0.6B (Apache-2.0, ungated; 1024 dimensions) served by a second llama-server
with `--embedding --pooling last` (deploy: the `embed` service; on a Mac, `birdseye ai install`). Any
OpenAI-compatible `/v1/embeddings` endpoint works. The server appends the end-of-text token the model pools
on, and normalises the vector; `fit` cuts a larger model's vector to 1024 (Matryoshka) and normalises again.

What is embedded:

* a **report**: its title and summary (`report_text`), as a document, with no instruction. Fault linking
  compares two reports' vectors (`similarity`);
* a **guide chunk** (T7.26, protocols.py): its guide's title, its heading path and its text, as a document;
* a **transcript** (search.py): the scouter's checked words, or what speech recognition heard, as a document.
  Its owner is the session.

A query (protocols.py: a report's summary, or a question; search.py: what was typed) is embedded with Qwen3-Embedding's instruction
prefix (`query_text`); documents never are.

The job runs on the `extract` queue, where the worker that talks to the models is. It is queued when a
report's fields are extracted (`fv:extract`, `fv:reextract`), when a scouter's check changes the words, when a
guide version is indexed, and by `fieldvoice-admin reembed` after a model change. A text whose sha256 and model match the stored row is not embedded again. With no
`FV_EMBED_URL` the job does nothing, and everything that reads embeddings works without them.
"""

from __future__ import annotations

import asyncio
import hashlib
import json
import math
import urllib.error
import urllib.request
from collections.abc import Sequence
from typing import Any, Protocol
from uuid import UUID

import procrastinate

from . import jobqueue

DIM = 1024
KINDS = ("report", "guide_chunk", "transcript")
TRANSCRIPT_CHARS = 6000   # of a long one, its start
# Qwen3-Embedding's query format: "Instruct: {task}\nQuery: {text}". One task per use.
TASKS = {
    "protocol": "Given a utility field report or a field worker's question, retrieve the procedure "
                "sections that apply",
    "related_reports": "Given a utility field report, retrieve other field reports about the same hazard",
    "search": "Given a search by a utility dispatcher, retrieve the field reports that match it",
}


class EmbedderUnavailable(Exception):
    pass


class Embedder(Protocol):
    model: str

    async def embed(self, texts: Sequence[str]) -> list[list[float]]: ...


def fit(vec: Sequence[float], dim: int = DIM) -> list[float]:
    """[vec] at [dim] dimensions (its first [dim], Matryoshka), L2-normalised."""
    if len(vec) < dim:
        raise EmbedderUnavailable(f"the embedding model gave {len(vec)} dimensions; {dim} are needed")
    v = [float(x) for x in vec[:dim]]
    n = math.sqrt(sum(x * x for x in v))
    if not math.isfinite(n) or n == 0:
        raise EmbedderUnavailable("the embedding model gave a zero or non-finite vector")
    return [x / n for x in v]


def query_text(task: str, text: str) -> str:
    return f"Instruct: {TASKS[task]}\nQuery: {text}"


def literal(vec: Sequence[float]) -> str:
    """pgvector's text form, cast with `::vector` in SQL (psycopg has no adapter for the type)."""
    return "[" + ",".join(f"{x:.7g}" for x in vec) + "]"


def parse(text: str) -> list[float]:
    return [float(x) for x in text.strip("[]").split(",")] if text and text != "[]" else []


def cosine(a: Sequence[float], b: Sequence[float]) -> float:
    return sum(x * y for x, y in zip(a, b, strict=True))   # both normalised


class LlamaEmbedder:
    """llama.cpp's llama-server with `--embedding` (or any OpenAI-compatible embeddings endpoint)."""

    def __init__(self, url: str, model: str, timeout_s: float = 20.0) -> None:
        self.url = url.rstrip("/") + "/embeddings"
        self.model, self.timeout_s = model, timeout_s

    async def embed(self, texts: Sequence[str]) -> list[list[float]]:
        return await asyncio.to_thread(self._call, list(texts))

    def _call(self, texts: list[str]) -> list[list[float]]:
        body = {"model": self.model, "input": texts, "encoding_format": "float"}
        req = urllib.request.Request(self.url, data=json.dumps(body).encode(), method="POST",
                                     headers={"Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=self.timeout_s) as r:  # noqa: S310 (local URL only)
                data = json.load(r)["data"]
            out = [fit(e["embedding"]) for e in sorted(data, key=lambda e: e["index"])]
        except (urllib.error.URLError, TimeoutError, KeyError, TypeError, ValueError) as e:
            raise EmbedderUnavailable(f"the embedding model didn't answer: {e}") from e
        if len(out) != len(texts):
            raise EmbedderUnavailable(f"the embedding model gave {len(out)} vectors for {len(texts)} texts")
        return out


def report_text(body: dict[str, Any]) -> str:
    """What a report's vector is made from: its title and summary (the extraction's one-sentence summary,
    or the transcript's start when the rules made it). Empty when it has neither."""
    title = (body.get("title") or "").strip()
    summary = ((body.get("fields") or {}).get("summary") or "").strip()
    if summary and title and summary.lower().startswith(title.lower()):
        return summary
    return ". ".join(p for p in (title, summary) if p)


def chunk_text(title: str, section_path: str, text: str) -> str:
    """What a guide chunk's vector is made from: the guide's title and the chunk's heading path, then its text."""
    head = f"{title}: {section_path}" if section_path else title
    return f"{head}\n{text}"


async def source_text(conn, kind: str, owner_id: str) -> str | None:
    """The text to embed for an owner, or None when there is nothing (gone, withdrawn, a placeholder)."""
    if kind == "report":
        row = await (await conn.execute(
            "SELECT body, placeholder, review_state FROM app.report WHERE id = %s", (owner_id,))).fetchone()
        if row is None or row["placeholder"] or row["review_state"] == "withdrawn":
            return None
        return report_text(row["body"]) or None
    if kind == "guide_chunk":
        row = await (await conn.execute(
            "SELECT c.section_path, c.text, g.title FROM app.guide_chunk c JOIN app.guide g ON g.id = c.guide_id "
            "WHERE c.id = %s", (owner_id,))).fetchone()
        if row is None:
            return None
        return chunk_text(row["title"], row["section_path"], row["text"])
    if kind == "transcript":
        row = await (await conn.execute(
            "SELECT coalesce(v.verified_text, t.text) AS text FROM app.session_transcript t "
            "LEFT JOIN app.session_verification v ON v.session_id = t.session_id "
            "AND v.mode IN ('scouter', 'urgent_after') WHERE t.session_id = %s", (owner_id,))).fetchone()
        return (row["text"][:TRANSCRIPT_CHARS].strip() or None) if row else None
    raise ValueError(f"no text source for {kind!r}")


async def store(conn, org_id: Any, kind: str, owner_id: str, model: str, text: str, vec: Sequence[float]) -> None:
    await conn.execute(
        "INSERT INTO app.text_embedding (org_id, owner_kind, owner_id, model, dim, vec, content_sha256) "
        "VALUES (%s, %s, %s, %s, %s, %s::vector, %s) ON CONFLICT (org_id, owner_kind, owner_id, model) DO UPDATE "
        "SET vec = EXCLUDED.vec, content_sha256 = EXCLUDED.content_sha256, created_at = now()",
        (org_id, kind, owner_id, model, DIM, literal(vec), sha(text)))


def sha(text: str) -> bytes:
    return hashlib.sha256(text.encode()).digest()


async def vector_of(conn, kind: str, owner_id: str, model: str) -> list[float] | None:
    row = await (await conn.execute(
        "SELECT vec::text AS v FROM app.text_embedding WHERE owner_kind = %s AND owner_id = %s AND model = %s",
        (kind, owner_id, model))).fetchone()
    return parse(row["v"]) if row else None


async def similarity(conn, kind: str, owner_id: str, others: Sequence[str],
                     model: str | None = None) -> dict[str, float]:
    """Cosine similarity of [owner_id]'s vector to each of [others] that has one of the same model ([model],
    or any; with several, [owner_id]'s newest vector decides)."""
    others = [o for o in others if o != owner_id]
    if not others:
        return {}
    rows = await (await conn.execute(
        "SELECT DISTINCT ON (o.owner_id) o.owner_id, 1 - (o.vec <=> m.vec) AS sim FROM app.text_embedding m "
        "JOIN app.text_embedding o ON o.owner_kind = m.owner_kind AND o.model = m.model "
        "WHERE m.owner_kind = %s AND m.owner_id = %s AND (%s::text IS NULL OR m.model = %s) "
        "AND o.owner_id = ANY(%s) ORDER BY o.owner_id, m.created_at DESC",
        (kind, owner_id, model, model, others))).fetchall()
    return {r["owner_id"]: float(r["sim"]) for r in rows}


async def nearest(conn, kind: str, vec: Sequence[float], model: str, k: int = 8,
                  ef_search: int = 100) -> list[tuple[str, float]]:
    """The [k] owners of [kind] nearest [vec] (cosine), with their similarity, through the HNSW index.
    Iterative scans (pgvector 0.8+) keep going until [k] rows pass the filters (kind, model, the org's RLS);
    `strict_order` keeps the results in distance order."""
    await conn.execute("SELECT set_config('hnsw.iterative_scan', 'strict_order', true), "
                       "set_config('hnsw.ef_search', %s, true)", (str(ef_search),))
    rows = await (await conn.execute(
        "SELECT owner_id, 1 - (vec <=> %s::vector) AS sim FROM app.text_embedding "
        "WHERE owner_kind = %s AND model = %s ORDER BY vec <=> %s::vector LIMIT %s",
        (literal(vec), kind, model, literal(vec), k))).fetchall()
    return [(r["owner_id"], float(r["sim"])) for r in rows]


async def enqueue(conn, org_id: Any, kind: str, owner_id: str) -> None:
    """In the caller's transaction: embed [owner_id] once it commits (`fv:embed`, queue `extract`)."""
    if kind not in KINDS:
        raise ValueError(f"unknown embedding owner kind {kind!r}")
    await jobqueue.enqueue(conn, "fv:embed", queue="extract",
                           args={"org_id": str(org_id), "kind": kind, "owner_id": owner_id},
                           key=f"embed:{kind}:{owner_id}")


# A model that is down or restarting: try again for about half an hour, then leave it (reembed catches up).
@jobqueue.tasks.task(name="embed", queue="extract", retry=procrastinate.RetryStrategy(
    max_attempts=8, wait=30, linear_wait=60, retry_exceptions={EmbedderUnavailable}))
async def embed(org_id: str, kind: str, owner_id: str) -> None:
    res = jobqueue.resources()
    embedder: Embedder | None = getattr(res, "embedder", None)
    if embedder is None:
        return
    org = UUID(org_id)
    async with res.db.tx(org) as conn:
        text = await source_text(conn, kind, owner_id)
        if text is None:
            return
        row = await (await conn.execute(
            "SELECT content_sha256 FROM app.text_embedding WHERE owner_kind = %s AND owner_id = %s AND model = %s",
            (kind, owner_id, embedder.model))).fetchone()
        if row is not None and bytes(row["content_sha256"]) == sha(text):
            return
    (vec,) = await embedder.embed([text])
    async with res.db.tx(org) as conn:
        if await source_text(conn, kind, owner_id) != text:
            return                 # changed meanwhile: the change queued its own job
        await store(conn, org, kind, owner_id, embedder.model, text, vec)
        if kind == "report":
            # Linking reads the similarity (T7.22); its first run may have come before the vector.
            fault = await (await conn.execute("SELECT id FROM app.hazard_flag WHERE report_id = %s",
                                              (owner_id,))).fetchone()
            if fault is not None:
                from .linking import enqueue as find_links

                await find_links(conn, org, fault["id"])


REEMBED_SQL = """
SELECT 'report' AS kind, r.id, r.created_at FROM app.report r
WHERE NOT r.placeholder AND r.review_state <> 'withdrawn'
  AND NOT EXISTS (SELECT 1 FROM app.text_embedding e WHERE e.owner_kind = 'report' AND e.owner_id = r.id
                  AND e.model = %(m)s)
UNION ALL
SELECT 'guide_chunk', c.id, c.created_at FROM app.guide_chunk c
JOIN app.guide g ON g.id = c.guide_id AND g.current_version = c.version AND g.retired_at IS NULL
WHERE NOT EXISTS (SELECT 1 FROM app.text_embedding e WHERE e.owner_kind = 'guide_chunk' AND e.owner_id = c.id
                  AND e.model = %(m)s)
UNION ALL
SELECT 'transcript', t.session_id, t.created_at FROM app.session_transcript t
WHERE EXISTS (SELECT 1 FROM app.report r WHERE r.session_id = t.session_id)
  AND NOT EXISTS (SELECT 1 FROM app.text_embedding e WHERE e.owner_kind = 'transcript' AND e.owner_id = t.session_id
                  AND e.model = %(m)s)
ORDER BY kind, created_at DESC  -- guide_chunk sorts first
"""


@jobqueue.tasks.task(name="reembed", queue="maint")
async def reembed(org_id: str, model: str) -> None:
    """`fieldvoice-admin reembed`: an `fv:embed` job for each of the org's reports and transcripts, and each chunk
    of its live guides, with no vector from [model]: guides first (retrieval needs them all), then the rest, newest
    first."""
    res = jobqueue.resources()
    org = UUID(org_id)
    async with res.db.tx(org) as conn:
        for row in await (await conn.execute(REEMBED_SQL, {"m": model})).fetchall():
            await enqueue(conn, org, row["kind"], row["id"])
