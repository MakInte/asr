"""Search over reports, their transcripts and fault notes: `GET /search`.

Four ways to match, each a ranked list:

* **number**: the short name the console shows (`FLT-0413`, `RPT-1A2B`: the end of the id) or a whole id;
* **asset**: the text is the id or name of an asset in the register. The faults on it, or on anything it
  feeds, are found: a feeder's name finds the faults on that feeder;
* **words**: every word, in any form ("leaking" finds "leaks"), in a report's title, summary, hazard and
  asset, in its transcript (the scouter's checked words where there are some), or in a fault's note and the
  notes of its changes. Web-search syntax: "a phrase", -not, or;
* **meaning**: the transcripts whose embedding is nearest the text's (a report without one: its summary's),
  from `FLOOR` similarity up. evals/search has the figures this and the weights come from.

A number comes first; the rest are merged by reciprocal rank. A fault filed from a report is one result with
it. With no embedding model, or none that answers within `EMBED_TIMEOUT_S`, `meaning` is false in the answer
and the rest still works; if then no record has every word, those with some of them are given instead
(`some_words`).

Who sees what: every list reads `app.report` or `app.hazard_flag` under the caller's row security (their org,
their territories, a field worker's own reports), and transcripts and vectors only through those.
"""

from __future__ import annotations

import re
from typing import Annotated, Any, Iterable, Literal

from fastapi import APIRouter, Depends, Query, Request

from . import embed
from .access import permit
from .db import Principal
from .pipeline.numbers import normalize_id
from .problems import ApiError

router = APIRouter(tags=["reports"])

FLOOR = 0.5
K_WORDS, K_MEANING, K_ASSETS = 200, 20, 20000
EMBED_TIMEOUT_S = 3.0
WEIGHT = {"asset": 3.0, "words": 2.0, "some_words": 2.0, "meaning": 1.0}
RRF = 60
SNIPPET = 180
REF_RE = re.compile(r"\b(flt|rpt)[-_ ]?([0-9a-f]{4,32})\b", re.I)
WORD_RE = re.compile(r"[^\W\d_]+|\d\w*")

Key = tuple[str, str]   # ("fault" | "report", id)

#: A storm's faults carry its id; its reports are those made while it was on (as `listReports`).
REPORT_WHERE = """NOT r.placeholder AND (%(storm)s::text IS NULL OR EXISTS (
  SELECT 1 FROM app.storm_event s WHERE s.id = %(storm)s AND r.created_at >= s.started_at
                                    AND r.created_at <= coalesce(s.ended_at, now())))"""
FAULT_WHERE = "(%(storm)s::text IS NULL OR f.storm_event_id = %(storm)s)"
#: A report `r`'s transcript `t`: what the scouter checked, else what speech recognition heard.
TRANSCRIPT_JOIN = """LEFT JOIN LATERAL (
  SELECT coalesce(v.verified_text, m.text) AS text,
         CASE WHEN v.verified_text IS NULL THEN m.search ELSE v.search END AS search
  FROM app.session_transcript m LEFT JOIN app.session_verification v
    ON v.session_id = m.session_id AND v.mode IN ('scouter', 'urgent_after')
  WHERE m.session_id = r.session_id LIMIT 1) t ON true"""

NUMBER_SQL = f"""
SELECT 'fault' AS kind, f.id, f.created_at FROM app.hazard_flag f
WHERE right(f.id, length(%(hex)s)) = %(hex)s AND %(prefix)s = 'flt' AND {FAULT_WHERE}
UNION ALL
SELECT 'report', r.id, r.created_at FROM app.report r
WHERE right(r.id, length(%(hex)s)) = %(hex)s AND %(prefix)s = 'rpt' AND {REPORT_WHERE}
ORDER BY created_at DESC LIMIT 20"""

ASSET_SQL = f"""
WITH RECURSIVE hit AS (
  SELECT a.id, coalesce(a.name, a.external_id) AS name FROM app.asset a
  WHERE a.ref_norm = %(norm)s AND a.retired_at IS NULL
  UNION
  SELECT a.id, coalesce(a.name, a.external_id) FROM app.asset a WHERE a.name_norm = %(norm)s AND a.retired_at IS NULL
), below(id, name) AS (
  SELECT id, name FROM hit
  UNION
  SELECT a.id, b.name FROM app.asset a JOIN below b ON a.parent_id = b.id
), few AS (SELECT id, min(name) AS name FROM (SELECT * FROM below LIMIT {K_ASSETS}) x GROUP BY id)
SELECT 'fault' AS kind, f.id, few.name FROM app.hazard_flag f JOIN few ON few.id = f.asset_id
WHERE {FAULT_WHERE} ORDER BY f.created_at DESC LIMIT {K_WORDS}"""

STRICT = "websearch_to_tsquery('pg_catalog.english', app.search_text(%(q)s))"
ANY = "replace(plainto_tsquery('pg_catalog.english', app.search_text(%(q)s))::text, ' & ', ' | ')::tsquery"
WORDS_SQL = """
WITH q AS MATERIALIZED (SELECT {query} AS q), noted AS MATERIALIZED (
  SELECT DISTINCT x.flag_id FROM app.hazard_flag_revision x, q WHERE x.search @@ q.q
), found AS (
  SELECT 'report' AS kind, r.id, r.created_at, ts_rank(r.search || coalesce(t.search, ''), q.q) AS rank
  FROM q, app.report r {transcript} WHERE r.search || coalesce(t.search, '') @@ q.q AND {reports}
  UNION ALL
  SELECT 'fault', f.id, f.created_at, ts_rank(f.search, q.q) FROM q, app.hazard_flag f
  WHERE (f.search @@ q.q OR f.id IN (SELECT flag_id FROM noted)) AND {faults}
)
SELECT kind, id FROM found ORDER BY rank DESC, created_at DESC LIMIT {limit}"""

MEANING_SQL = f"""
SELECT r.id, 1 - (e.vec <=> %(v)s::vector) AS sim FROM app.text_embedding e
JOIN app.report r ON {{owner}} WHERE e.owner_kind = '{{kind}}' AND e.model = %(m)s
  AND r.review_state <> 'withdrawn' AND {REPORT_WHERE} {{only}}
ORDER BY e.vec <=> %(v)s::vector LIMIT {K_MEANING}"""
BY_TRANSCRIPT = MEANING_SQL.format(owner="r.session_id = e.owner_id", kind="transcript", only="")
BY_SUMMARY = MEANING_SQL.format(owner="r.id = e.owner_id", kind="report", only="""AND NOT EXISTS (
  SELECT 1 FROM app.text_embedding o WHERE o.owner_kind = 'transcript' AND o.owner_id = r.session_id
                                       AND o.model = e.model)""")


def fuse(lists: dict[str, list[Any]]) -> list[tuple[Any, list[str]]]:
    """The keys of the ranked [lists] in one order, each with the lists it is in: those by `number` first, then
    by the sum of weight / (60 + rank)."""
    score: dict[Any, float] = {}
    by: dict[Any, list[str]] = {}
    for name, keys in lists.items():
        for n, key in enumerate(dict.fromkeys(keys)):
            score[key] = score.get(key, 0) + (1000 - n if name == "number" else WEIGHT[name] / (RRF + n))
            by.setdefault(key, []).append(name)
    return [(k, by[k]) for k in sorted(score, key=lambda k: -score[k])]


def tokens(text: str) -> list[re.Match[str]]:
    return list(WORD_RE.finditer(text))


def marks(text: str, hits: set[str]) -> list[tuple[int, int]]:
    """Where [text] has one of the words [hits] (lower case). A lone letter counts only as the start of an id
    whose number is a hit too: the P of "P-1043"."""
    ts = tokens(text)
    ok = [t.group().lower() in hits for t in ts]
    for i, t in enumerate(ts):
        if ok[i] and len(t.group()) == 1 and t.group().isalpha():
            ok[i] = i + 1 < len(ts) and ok[i + 1] and ts[i + 1].group()[0].isdigit() and ts[i + 1].start() - t.end() <= 1
    return [t.span() for t, o in zip(ts, ok) if o]


def snippet(text: str, hits: set[str], size: int = SNIPPET) -> list[dict[str, Any]]:
    """About [size] characters of [text] around most of the [hits], in parts: `{text, hit}`."""
    text = " ".join(text.split())
    found = marks(text, hits)
    start = 0
    if found and len(text) > size:
        best = max(found, key=lambda s: (sum(1 for a, b in found if s[0] <= a and b <= s[0] + size - 40), -s[0]))
        start = max(0, best[0] - 40)
        if start:
            start = text.find(" ", start, best[0]) + 1 or best[0]
    end = len(text)
    if end - start > size:
        end = text.rfind(" ", start + 1, start + size + 1)
        end = end if end > start else start + size
    parts: list[dict[str, Any]] = []

    def add(s: str, hit: bool) -> None:
        if s:
            parts.append({"text": s, "hit": hit})
    at = start
    for a, b in found:
        if a >= at and b <= end:
            add(text[at:a], False)
            add(text[a:b], True)
            at = b
    add(text[at:end], False)
    if parts and start:
        parts.insert(0, {"text": "…", "hit": False})
    if parts and end < len(text):
        parts.append({"text": "…", "hit": False})
    return parts


async def matching_words(conn, q: str, texts: Iterable[str]) -> set[str]:
    """The words of [texts] that match a word of [q] in any form, lower case."""
    words = sorted({t.group().lower() for text in texts for t in tokens(text)})
    rows = await (await conn.execute(
        f"SELECT w FROM unnest(%(w)s::text[]) w, (SELECT {ANY} AS q) q "
        "WHERE to_tsvector('pg_catalog.english', w) @@ q.q", {"w": words, "q": q})).fetchall()
    return {r["w"] for r in rows}


def embedder(app) -> embed.Embedder | None:
    """The embedding model with a short timeout: a person is waiting."""
    em, s = getattr(app.state, "search_embedder", None), app.state.settings
    if em is None and s.embed_url:
        em = app.state.search_embedder = embed.LlamaEmbedder(s.embed_url, s.embed_model,
                                                             min(s.embed_timeout_s, EMBED_TIMEOUT_S))
    return em


async def lists(conn, q: str, storm: str | None, vec: list[float] | None,
                model: str | None) -> tuple[dict[str, list[Key]], dict[Key, str]]:
    """What each way of matching finds, best first; and for a fault found by its asset, the asset's name."""
    args: dict[str, Any] = {"q": q, "storm": storm}
    out: dict[str, list[Key]] = {"number": [], "asset": [], "words": [], "meaning": []}

    async def run(sql: str, **more) -> list[dict[str, Any]]:
        return await (await conn.execute(sql, {**args, **more})).fetchall()

    for prefix, digits in REF_RE.findall(q):
        out["number"] += [(r["kind"], r["id"]) for r in
                          await run(NUMBER_SQL, prefix=prefix.lower(), hex=digits.lower())]
    via: dict[Key, str] = {}
    norm = normalize_id(q)
    if norm and len(q) <= 200:
        for r in await run(ASSET_SQL, norm=norm):
            via[(r["kind"], r["id"])] = r["name"]
        out["asset"] = list(via)
    words = lambda query: WORDS_SQL.format(query=query, transcript=TRANSCRIPT_JOIN, reports=REPORT_WHERE,  # noqa: E731
                                           faults=FAULT_WHERE, limit=K_WORDS)
    out["words"] = [(r["kind"], r["id"]) for r in await run(words(STRICT))]
    if vec is not None:
        await conn.execute("SELECT set_config('hnsw.iterative_scan', 'strict_order', true), "
                           "set_config('hnsw.ef_search', '100', true)")
        rows = [r for sql in (BY_TRANSCRIPT, BY_SUMMARY) for r in await run(sql, v=embed.literal(vec), m=model)]
        rows = sorted((r for r in rows if r["sim"] >= FLOOR), key=lambda r: -r["sim"])[:K_MEANING]
        out["meaning"] = [("report", r["id"]) for r in rows]
    elif not any(out.values()):
        longer = " ".join(t.group() for t in tokens(q) if len(t.group()) > 1)   # the P of P-1043 is in every id
        out["some_words"] = [(r["kind"], r["id"]) for r in await run(words(ANY), q=longer)]
    return out, via


async def folded(conn, found: dict[str, list[Key]]) -> dict[str, list[Key]]:
    """A report that filed a fault the caller may see stands under that fault."""
    ids = list({i for keys in found.values() for kind, i in keys if kind == "report"})
    rows = await (await conn.execute("SELECT id, report_id FROM app.hazard_flag WHERE report_id = ANY(%s)",
                                     (ids,))).fetchall()
    fault = {r["report_id"]: r["id"] for r in rows}
    return {name: [("fault", fault[i]) if kind == "report" and i in fault else (kind, i) for kind, i in keys]
            for name, keys in found.items()}


FAULTS_SQL = """
SELECT f.id, f.report_id, f.hazard_type, f.severity, f.status, f.note, f.created_at,
       ST_X(f.geom::geometry) AS lon, ST_Y(f.geom::geometry) AS lat,
       ARRAY(SELECT x.note FROM app.hazard_flag_revision x WHERE x.flag_id = f.id AND x.note IS NOT NULL
             ORDER BY x.version DESC LIMIT 20) AS notes
FROM app.hazard_flag f WHERE f.id = ANY(%s)"""
REPORTS_SQL = f"""
SELECT r.id, r.severity, r.review_state, r.urgent, r.created_at, r.body->>'title' AS title,
       r.body#>>'{{fields,summary}}' AS summary, r.body#>>'{{fields,hazard}}' AS hazard,
       r.body#>'{{location,point}}' AS point, t.text AS transcript
FROM app.report r {TRANSCRIPT_JOIN} WHERE r.id = ANY(%s)"""


async def items(conn, q: str, page: list[tuple[Key, list[str]]], via: dict[Key, str]) -> list[dict[str, Any]]:
    faults = {r["id"]: r for r in await (await conn.execute(
        FAULTS_SQL, ([i for (kind, i), _ in page if kind == "fault"],))).fetchall()}
    wanted = [i for (kind, i), _ in page if kind == "report"] + [f["report_id"] for f in faults.values() if f["report_id"]]
    reports = {r["id"]: r for r in await (await conn.execute(REPORTS_SQL, (wanted,))).fetchall()}

    def sources(f: dict | None, r: dict | None) -> list[tuple[str, str]]:
        out = [("note", f["note"])] if f else []
        if r:
            title, summary = r["title"] or "", r["summary"] or ""
            out += [("transcript", r["transcript"]),
                    ("report", summary if summary.lower().startswith(title.lower()) else f"{title}. {summary}".strip(". "))]
        return [(w, t) for w, t in out + [("history", n) for n in (f["notes"] if f else [])] if t]

    rows = []
    for (kind, i), by in page:
        f = faults.get(i) if kind == "fault" else None
        r = reports.get(f["report_id"] if f else i)
        if f or r:                       # else gone since it was found
            rows.append((kind, i, by, f, r, sources(f, r)))
    hits = await matching_words(conn, q, [t for *_, s in rows for _, t in s])
    out = []
    for kind, i, by, f, r, src in rows:
        texts = [(w, t, len({t[a:b].lower() for a, b in marks(t, hits)})) for w, t in src]
        if "meaning" in by and "words" not in by:      # what was compared, not a word it happens to share
            texts = [x for x in texts if x[0] in ("transcript", "report")][:1] or texts
        where, text, _ = max(texts, key=lambda x: x[2]) if texts else (None, "", 0)
        point = {"type": "Point", "coordinates": [f["lon"], f["lat"]]} if f else r["point"]
        out.append({
            "kind": kind, "id": i, "report_id": r["id"] if r else None, "matched": by, "asset": via.get((kind, i)),
            "title": r["title"] if r else None, "hazard_type": f["hazard_type"] if f else r["hazard"],
            "severity": (f or r)["severity"], "state": f["status"] if f else r["review_state"],
            "urgent": bool(r and r["urgent"]), "created_at": (f or r)["created_at"].isoformat(), "point": point,
            "where": where, "snippet": snippet(text, hits)})
    return out


@router.get("/search", operation_id="searchReportsAndFaults")
async def search(request: Request, q: Annotated[str, Query(min_length=2, max_length=200)],
                 p: Principal = Depends(permit("report.read")),
                 kind: Annotated[Literal["fault", "report"] | None, Query()] = None,
                 storm_event_id: Annotated[str | None, Query(pattern=r"^stm_[0-9a-f]{32}$")] = None,
                 limit: Annotated[int, Query(ge=1, le=50)] = 20):
    """Reports and faults the caller may see that match `q`, best first, each with why and the words around it."""
    q = " ".join(q.replace("\0", " ").split())
    if len(q) < 2:
        raise ApiError(422, "schema_invalid_fields", "q needs at least two characters",
                       errors=[{"pointer": "/q", "message": "at least two characters"}])
    em, vec = embedder(request.app), None
    if em is not None:
        try:
            (vec,) = await em.embed([embed.query_text("search", q)])
        except embed.EmbedderUnavailable:
            em = None
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        found, via = await lists(conn, q, storm_event_id, vec, em.model if em else None)
        ranked = fuse(found if kind == "report" else await folded(conn, found))
        ranked = [x for x in ranked if kind is None or x[0][0] == kind]
        page = await items(conn, q, ranked[:limit], via)
    return {"query": q, "meaning": vec is not None, "count": len(ranked), "items": page}
