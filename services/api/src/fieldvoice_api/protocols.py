"""Protocol retrieval (Rscribe plan T7.26): the procedures in the org's guides that apply to a report, and
answers to a scouter's question, each resting on quotes the server has checked word for word.

Indexing (`fv:index_guide`, queued by each guide upload, guides.py):

1. the text: a PDF's text layer (pypdf; a scanned PDF has none, and there is no OCR), Markdown as it is.
   Images and videos have no text and get no chunks;
2. chunks: cut at headings (Markdown `#`, or numbered headings such as "4.2 Downed conductors" in a PDF),
   the heading line itself left out (it is in the path; a heading with no text under it makes no chunk),
   then packed by paragraph to about 400 tokens (`MAX_WORDS`), a long paragraph cut by words with an
   overlap. Each chunk keeps its heading path ("4 Hazards > 4.2 Downed conductors") and its place in the
   text, and its `text` is exactly that slice, so a quote found in a chunk has a place in the document;
3. one `fv:embed` job per chunk (embed.py), as a document.

A new version is indexed on its own; the old version's chunks stay, because reports cited them. Only
chunks of a guide's current version, while the guide isn't retired, are searched.

Retrieval: the query (a report's summary, hazard and asset type, or the question) is embedded with the
Qwen3-Embedding query instruction and the `k` nearest chunks are taken (pgvector HNSW). No reranker yet.

Grounding: the extraction model (llama-server) gets the chunks with labels (`c1`…) and must answer with quotes
tagged by label, through a JSON schema. `check` keeps a quote only when it is in its chunk: exactly, or with
only its whitespace differing (PDF text breaks lines mid-sentence); what is kept is always the chunk's own
characters, so every stored quote is a literal substring of the guide's text. The rest are dropped and
counted. An answer left with no quote is no answer.

* `fv:protocols` (queue `extract`) stores a report's refs in `app.report_protocol`, when the report is
  filed and when its title, summary, hazard or asset type change. Read by `GET /reports/{rid}/protocols`
  (the phone's read-back) and inside `GET /reports/{rid}` (the dashboard).
* `POST /protocols/ask {question}` answers at once, in the shape the review bundle's `answer` has.

Without `FV_EMBED_URL` and `FV_LLM_URL` nothing is retrieved: the jobs do nothing and `ask` answers 503.
"""

from __future__ import annotations

import asyncio
import hashlib
import io
import json
import re
import urllib.error
import urllib.request
from dataclasses import dataclass
from typing import Annotated, Any
from uuid import UUID

import procrastinate
from fastapi import APIRouter, Depends, Path, Request
from psycopg.types.json import Jsonb
from pydantic import Field

from . import embed, jobqueue, sealed
from .access import allows, permit
from .db import Principal
from .faults import _Closed, parse
from .pipeline.extract import ExtractorUnavailable
from .pipeline.schema_subset import validate
from .problems import not_found, unavailable
from .sessions import read_json

router = APIRouter(tags=["protocols"])

MAX_WORDS = 300          # about 400 tokens of English
OVERLAP_WORDS = 40
MAX_CHUNK_CHARS = 20000
K = 8
MIN_QUOTE_CHARS = 12
MAX_REFS = 3

# ---- text and chunks ----------------------------------------------------------------------------------


def extract_text(data: bytes, content_type: str) -> tuple[str | None, str | None]:
    """(text, note): the guide's text, or None with why there is none."""
    if content_type == "text/markdown":
        return data.decode("utf-8", errors="replace").replace("\r\n", "\n").replace("\r", "\n"), None
    if content_type == "application/pdf":
        from pypdf import PdfReader
        from pypdf.errors import PdfReadError

        try:
            reader = PdfReader(io.BytesIO(data))
            if reader.is_encrypted:
                return None, "the PDF is encrypted"
            text = "\n\n".join((page.extract_text() or "").strip() for page in reader.pages)
        except (PdfReadError, ValueError, KeyError, TypeError) as e:
            return None, f"the PDF can't be read: {str(e)[:200]}"
        if not text.strip():
            return None, "the PDF has no text layer (a scan?); there is no OCR"
        return text, None
    return None, f"{content_type} has no text to search"


@dataclass(frozen=True)
class Chunk:
    seq: int
    section_path: str
    char_start: int
    char_end: int
    text: str


_MD_HEADING = re.compile(r"^(#{1,6})[ \t]+(.+?)[ \t]*#*[ \t]*$", re.M)
_NUM_HEADING = re.compile(r"^[ \t]*((?:\d{1,3}\.){0,4}\d{1,3})\.?[ \t]+([A-Z][^\n]{1,100})$", re.M)
_PARAGRAPH = re.compile(r"(?:[^\n]*\S[^\n]*(?:\n|$))+")
_WORD = re.compile(r"\S+")


def headings(text: str, markdown: bool) -> list[tuple[int, int, str]]:
    """(position, level, title) of each heading, in order."""
    if markdown:
        out, fence = [], False
        for line in re.finditer(r"^.*$", text, re.M):
            if line.group(0).lstrip().startswith("```"):
                fence = not fence
            elif not fence and (m := _MD_HEADING.match(line.group(0))):
                out.append((line.start(), len(m.group(1)), m.group(2).strip()))
        return out
    out = []
    for m in _NUM_HEADING.finditer(text):
        title = m.group(2).strip()
        # "1. Call dispatch first." is a step, not a heading: headings are short and don't end a sentence.
        if title[-1] in ".,;:" or len(title.split()) > 12:
            continue
        out.append((m.start(), m.group(1).count(".") + 1, f"{m.group(1)} {title}"))
    return out


def chunks(text: str, markdown: bool) -> list[Chunk]:
    marks = headings(text, markdown)
    bounds = [(0, 0, "")] + marks if not marks or marks[0][0] > 0 else marks
    out: list[Chunk] = []
    stack: list[tuple[int, str]] = []
    for i, (start, level, title) in enumerate(bounds):
        end = bounds[i + 1][0] if i + 1 < len(bounds) else len(text)
        if title:
            while stack and stack[-1][0] >= level:
                stack.pop()
            stack.append((level, title))
        path = " > ".join(t for _, t in stack)[:1000]
        body = (text.find("\n", start, end) + 1 or end) if title else start   # the heading is in the path
        for s, e in _pack(text, body, end):
            e = min(e, s + MAX_CHUNK_CHARS)
            if re.search(r"\w", text[s:e]):
                out.append(Chunk(len(out), path, s, e, text[s:e]))
    return out


def _pack(text: str, start: int, end: int) -> list[tuple[int, int]]:
    """Spans of [start, end) of at most MAX_WORDS words, cut between paragraphs where it can."""
    paras = []
    for m in _PARAGRAPH.finditer(text, start, end):
        s, e = m.start(), m.end()
        while e > s and text[e - 1].isspace():
            e -= 1
        while s < e and text[s].isspace():
            s += 1
        if s < e:
            paras.append((s, e, len(_WORD.findall(text, s, e))))
    spans: list[tuple[int, int]] = []
    cur: list[tuple[int, int, int]] = []

    def flush() -> None:
        if cur:
            spans.append((cur[0][0], cur[-1][1]))

    for s, e, n in paras:
        if n > MAX_WORDS:
            flush()
            cur = []
            words = [w.span() for w in _WORD.finditer(text, s, e)]
            i = 0
            while i < len(words):
                j = min(i + MAX_WORDS, len(words))
                spans.append((words[i][0], words[j - 1][1]))
                if j == len(words):
                    break
                i = j - OVERLAP_WORDS
            continue
        if cur and sum(c[2] for c in cur) + n > MAX_WORDS:
            flush()
            last = cur[-1]
            cur = [last] if last[2] <= OVERLAP_WORDS * 2 and last[2] + n <= MAX_WORDS else []
        cur.append((s, e, n))
    flush()
    return spans


# ---- the model: quotes, checked -------------------------------------------------------------------------


@dataclass(frozen=True)
class Found:
    """A retrieved chunk, as the model and the check see it."""
    label: str
    chunk_id: str
    guide_id: str
    guide_title: str
    version: int
    section_path: str
    char_start: int
    text: str
    similarity: float


def ref_schema(labels: list[str]) -> dict[str, Any]:
    return {"type": "array", "maxItems": MAX_REFS, "items": {
        "type": "object", "additionalProperties": False, "required": ["chunk", "quote"],
        "properties": {"chunk": {"enum": labels or ["c0"]}, "quote": {"type": "string", "minLength": 1,
                                                                       "maxLength": 600}}}}


def cite_schema(labels: list[str]) -> dict[str, Any]:
    return {"type": "object", "additionalProperties": False, "required": ["refs"],
            "properties": {"refs": ref_schema(labels)}}


def ask_schema(labels: list[str]) -> dict[str, Any]:
    return {"type": "object", "additionalProperties": False, "required": ["answer", "refs"],
            "properties": {"answer": {"type": ["string", "null"], "maxLength": 600}, "refs": ref_schema(labels)}}


CITE_PROMPT = """You link a utility scouter's field report to the utility's own written procedures.
Below the report are numbered excerpts from the utility's guides. Choose at most three excerpts that tell the
crew what to do, or what to watch for, about this report. From each, copy one or two consecutive sentences
exactly as written: the same words, spelling and punctuation; nothing added, nothing left out in the middle.
Give the excerpt's number with each quote. If no excerpt applies, answer {"refs": []}. Answer with JSON only."""

ASK_PROMPT = """You answer a utility field worker's question from the utility's own guides, and only from them.
Below the question are numbered excerpts. If they answer it, give a short answer (one to three plain sentences,
to be read aloud) and quote, exactly as written, the sentences it rests on, each with its excerpt's number.
If they don't answer it, answer {"answer": null, "refs": []}. Never answer from general knowledge.
Answer with JSON only."""


def excerpts(found: list[Found]) -> str:
    return "\n\n".join(f"[{f.label}] {f.guide_title}" + (f" — {f.section_path}" if f.section_path else "")
                       + f"\n{f.text}" for f in found)


class LlmCiter:
    """The extraction model's llama-server (any OpenAI-compatible chat endpoint), held to a JSON schema."""

    def __init__(self, url: str, model: str, timeout_s: float = 60.0) -> None:
        self.url = url.rstrip("/") + "/chat/completions"
        self.model, self.timeout_s = model, timeout_s

    async def cite(self, report: str, found: list[Found]) -> list[dict]:
        out = await asyncio.to_thread(self._call, CITE_PROMPT, f"Report: {report}\n\nExcerpts:\n{excerpts(found)}",
                                      cite_schema([f.label for f in found]))
        return out["refs"]

    async def ask(self, question: str, found: list[Found]) -> tuple[str | None, list[dict]]:
        out = await asyncio.to_thread(self._call, ASK_PROMPT,
                                      f"Question: {question}\n\nExcerpts:\n{excerpts(found)}",
                                      ask_schema([f.label for f in found]))
        return out["answer"], out["refs"]

    def _call(self, system: str, user: str, schema: dict) -> dict:
        body = {"model": self.model, "temperature": 0, "max_tokens": 800,
                "messages": [{"role": "system", "content": system}, {"role": "user", "content": user}],
                "response_format": {"type": "json_schema", "json_schema": {"name": "refs", "schema": schema}},
                "chat_template_kwargs": {"enable_thinking": False}}
        req = urllib.request.Request(self.url, data=json.dumps(body).encode(), method="POST",
                                     headers={"Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=self.timeout_s) as r:  # noqa: S310 (local URL only)
                raw = json.load(r)["choices"][0]["message"]["content"]
            out = json.loads(raw)
        except (urllib.error.URLError, TimeoutError, KeyError, IndexError, ValueError, TypeError) as e:
            raise ExtractorUnavailable(f"the model didn't answer: {e}") from e
        if not isinstance(out, dict) or (wrong := validate(schema, out)):
            raise ExtractorUnavailable(f"the model's answer doesn't fit the schema: {out!r:.200}")
        return out


def locate(quote: str, text: str) -> tuple[int, int] | None:
    """Where the quote is in the text: exactly, or with only whitespace differing. None if it isn't."""
    q = quote.strip().strip("\"“”'").strip()
    if len(q) < MIN_QUOTE_CHARS:
        return None
    if (i := text.find(q)) >= 0:
        return i, i + len(q)
    m = re.search(r"\s+".join(map(re.escape, q.split())), text)
    return m.span() if m else None


def check(refs: list[dict], found: list[Found]) -> tuple[list[dict], int]:
    """(kept, dropped): each kept ref's quote is the chunk's own characters, with its place in the guide."""
    by_label = {f.label: f for f in found}
    kept, seen, dropped = [], set(), 0
    for r in refs:
        f = by_label.get(r.get("chunk"))
        span = locate(r.get("quote") or "", f.text) if f else None
        if f is None or span is None:
            dropped += 1
            continue
        s, e = f.char_start + span[0], f.char_start + span[1]
        if (f.guide_id, f.version, s, e) in seen:
            continue
        seen.add((f.guide_id, f.version, s, e))
        kept.append({"guide_id": f.guide_id, "guide_title": f.guide_title, "version": f.version,
                     "section": f.section_path, "quote": f.text[span[0]:span[1]], "offset": s, "length": e - s,
                     "chunk_id": f.chunk_id})
    return kept, dropped


# ---- retrieval -----------------------------------------------------------------------------------------


RETRIEVE_SQL = """
SELECT c.id, c.guide_id, c.version, c.section_path, c.text, c.char_start, g.title,
       1 - (e.vec <=> %(v)s::vector) AS sim
FROM app.text_embedding e
JOIN app.guide_chunk c ON c.id = e.owner_id
JOIN app.guide g ON g.id = c.guide_id AND g.current_version = c.version AND g.retired_at IS NULL
WHERE e.owner_kind = 'guide_chunk' AND e.model = %(m)s
  AND (%(every)s OR g.work_functions = '{}' OR g.work_functions && %(wf)s::text[])
ORDER BY e.vec <=> %(v)s::vector LIMIT %(k)s"""


async def retrieve(conn, vec: list[float], model: str, k: int = K,
                   work_functions: set[str] | None = None) -> list[Found]:
    """The [k] chunks nearest [vec] among the current versions of live guides; with [work_functions], only
    guides for everyone or for one of them."""
    await conn.execute("SELECT set_config('hnsw.iterative_scan', 'strict_order', true), "
                       "set_config('hnsw.ef_search', '100', true)")
    rows = await (await conn.execute(RETRIEVE_SQL, {"v": embed.literal(vec), "m": model, "k": k,
                                                    "every": work_functions is None,
                                                    "wf": sorted(work_functions or ())})).fetchall()
    return [Found(f"c{i + 1}", r["id"], r["guide_id"], r["title"], r["version"], r["section_path"],
                  r["char_start"], r["text"], float(r["sim"])) for i, r in enumerate(rows)]


def report_query(body: dict[str, Any]) -> str:
    """What a report asks of the guides: its summary (or title), hazard and asset type."""
    f = body.get("fields") or {}
    parts = [(f.get("summary") or body.get("title") or "").strip()]
    if f.get("hazard"):
        parts.append(f"Hazard: {str(f['hazard']).replace('_', ' ')}.")
    if f.get("asset_type"):
        parts.append(f"Equipment: {f['asset_type']}.")
    return " ".join(p for p in parts if p) if parts[0] else ""


def models(embedder, citer) -> str:
    return f"{embedder.model}|{citer.model}"


# ---- jobs ----------------------------------------------------------------------------------------------


async def enqueue_index(conn, org_id: Any, guide_id: str, version: int) -> None:
    await jobqueue.enqueue(conn, "fv:index_guide", queue="extract",
                           args={"org_id": str(org_id), "guide_id": guide_id, "version": version},
                           key=f"index_guide:{guide_id}:{version}")


async def enqueue_refs(conn, org_id: Any, report_id: str) -> None:
    await jobqueue.enqueue(conn, "fv:protocols", queue="extract",
                           args={"org_id": str(org_id), "report_id": report_id}, key=f"protocols:{report_id}")


@jobqueue.tasks.task(name="index_guide", queue="extract")
async def index_guide(org_id: str, guide_id: str, version: int) -> None:
    res = jobqueue.resources()
    org = UUID(org_id)
    async with res.db.tx(org) as conn:
        v = await (await conn.execute(
            "SELECT object_key, sha256, content_type, indexed_at FROM app.guide_version "
            "WHERE guide_id = %s AND version = %s", (guide_id, version))).fetchone()
    if v is None or v["indexed_at"] is not None:
        return
    secret = res.settings.content_key_secret
    data = sealed.unseal(secret, str(org), v["object_key"], await res.store.get(v["object_key"]))
    if hashlib.sha256(data).digest() != bytes(v["sha256"]):
        raise RuntimeError(f"guide {guide_id} v{version} doesn't match its hash")
    text, note = await asyncio.to_thread(extract_text, data, v["content_type"])
    found = chunks(text, v["content_type"] == "text/markdown") if text else []
    if text and not found:
        note = "the text has no words"
    async with res.db.tx(org) as conn:
        locked = await (await conn.execute(
            "SELECT indexed_at FROM app.guide_version WHERE guide_id = %s AND version = %s FOR UPDATE",
            (guide_id, version))).fetchone()
        if locked is None or locked["indexed_at"] is not None:
            return
        for c in found:
            row = await (await conn.execute(
                "INSERT INTO app.guide_chunk (org_id, guide_id, version, seq, section_path, text, char_start, "
                "char_end) VALUES (%s, %s, %s, %s, %s, %s, %s, %s) RETURNING id",
                (org, guide_id, version, c.seq, c.section_path, c.text, c.char_start, c.char_end))).fetchone()
            await embed.enqueue(conn, org, "guide_chunk", row["id"])
        await conn.execute("UPDATE app.guide_version SET indexed_at = now(), index_chunks = %s, index_note = %s "
                           "WHERE guide_id = %s AND version = %s", (len(found), note, guide_id, version))


@jobqueue.tasks.task(name="protocols", queue="extract", retry=procrastinate.RetryStrategy(
    max_attempts=8, wait=30, linear_wait=60, retry_exceptions={embed.EmbedderUnavailable, ExtractorUnavailable}))
async def report_refs(org_id: str, report_id: str) -> None:
    """The procedure refs of a report (`app.report_protocol`), unless its query and the models are as they
    were the last time."""
    res = jobqueue.resources()
    embedder, citer = getattr(res, "embedder", None), getattr(res, "citer", None)
    if embedder is None or citer is None:
        return
    org = UUID(org_id)
    async with res.db.tx(org) as conn:
        query = await _report_query(conn, report_id)
        if not query:
            return
        digest = embed.sha(f"{query}\0{models(embedder, citer)}")
        old = await (await conn.execute("SELECT query_sha256 FROM app.report_protocol WHERE report_id = %s",
                                        (report_id,))).fetchone()
        if old is not None and bytes(old["query_sha256"]) == digest:
            return
    (vec,) = await embedder.embed([embed.query_text("protocol", query)])
    async with res.db.tx(org) as conn:
        found = await retrieve(conn, vec, embedder.model)
    refs, dropped = check(await citer.cite(query, found), found) if found else ([], 0)
    async with res.db.tx(org) as conn:
        if await _report_query(conn, report_id) != query:
            return                     # changed meanwhile: the change queued its own run
        await conn.execute(
            "INSERT INTO app.report_protocol (org_id, report_id, refs, query_sha256, model, dropped) "
            "VALUES (%s, %s, %s, %s, %s, %s) ON CONFLICT (org_id, report_id) DO UPDATE SET refs = EXCLUDED.refs, "
            "query_sha256 = EXCLUDED.query_sha256, model = EXCLUDED.model, dropped = EXCLUDED.dropped, "
            "updated_at = now()", (org, report_id, Jsonb(refs), digest, models(embedder, citer), dropped))
        from .events import emit

        await emit(conn, org, "dashboard", "report")


async def _report_query(conn, report_id: str) -> str:
    row = await (await conn.execute("SELECT body, placeholder, review_state FROM app.report WHERE id = %s",
                                    (report_id,))).fetchone()
    if row is None or row["placeholder"] or row["review_state"] == "withdrawn":
        return ""
    return report_query(row["body"])


async def refs_of(conn, report_id: str) -> dict[str, Any] | None:
    row = await (await conn.execute("SELECT refs, model, dropped, updated_at FROM app.report_protocol "
                                    "WHERE report_id = %s", (report_id,))).fetchone()
    if row is None:
        return None
    return {"refs": row["refs"], "model": row["model"], "dropped": row["dropped"],
            "updated_at": row["updated_at"].isoformat()}


# ---- the api -------------------------------------------------------------------------------------------


Rid = Annotated[str, Path(min_length=1, max_length=64)]


class AskBody(_Closed):
    question: Annotated[str, Field(min_length=3, max_length=500)]


def _models(app) -> tuple[Any, Any]:
    s = app.state.settings
    em = getattr(app.state, "embedder", None)
    ci = getattr(app.state, "citer", None)
    if em is None and s.embed_url:
        em = app.state.embedder = embed.LlamaEmbedder(s.embed_url, s.embed_model, s.embed_timeout_s)
    if ci is None and s.llm_url:
        ci = app.state.citer = LlmCiter(s.llm_url, s.llm_model, s.llm_timeout_s)
    return em, ci


@router.post("/protocols/ask", operation_id="askProtocols")
async def ask(request: Request, p: Principal = Depends(permit("guide.read"))):
    """An answer from the guides the caller can read, with the quotes it rests on (each checked to be in
    its guide), or `covered: false`."""
    body: AskBody = parse(AskBody, await read_json(request, 4096))
    question = " ".join(body.question.split())
    em, ci = _models(request.app)
    if em is None or ci is None:
        raise unavailable("protocol answers need the embedding and extraction models (FV_EMBED_URL, FV_LLM_URL)")
    every = allows(p.roles, "guide.manage") or "auditor" in p.roles
    try:
        (vec,) = await em.embed([embed.query_text("protocol", question)])
        async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
            found = await retrieve(conn, vec, em.model,
                                   work_functions=None if every else set(request.state.access.work_functions))
        answer, raw = await ci.ask(question, found) if found else (None, [])
    except (embed.EmbedderUnavailable, ExtractorUnavailable) as e:
        raise unavailable(f"the models didn't answer: {e}") from e
    refs, dropped = check(raw, found)
    covered = bool(answer and answer.strip() and refs)
    return {"question": question, "answer": answer.strip() if covered else None, "covered": covered,
            "refused": False, "dropped": dropped,
            "citations": [{"doc_id": r["guide_id"], "version": str(r["version"]), "section_path": r["section"],
                           "quote": r["quote"], "title": r["guide_title"], "offset": r["offset"],
                           "length": r["length"]} for r in refs] if covered else []}


@router.get("/reports/{rid}/protocols", operation_id="getReportProtocols")
async def report_protocols(rid: Rid, request: Request, p: Principal = Depends(permit("report.read"))):
    """The procedures that apply to a report (`refs` empty when none do or none were found), or 404 while
    none have been looked for. A field worker sees those of their own reports (the report's RLS)."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        if await (await conn.execute("SELECT 1 FROM app.report WHERE id = %s", (rid,))).fetchone() is None:
            raise not_found("no such report")
        out = await refs_of(conn, rid)
    if out is None:
        raise not_found("no procedures looked up for this report yet")
    return out
