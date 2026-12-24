"""`fieldvoice-search-eval`: how well search (`GET /search`) finds the reports a question means.

    fieldvoice-search-eval --db postgresql://... [--url URL --model NAME] [--out evals/search/result.json]

evals/search/reports.jsonl holds synthetic reports; queries.jsonl holds what someone might type, each with the
reports it should find: an `id`, `words` from the report, a `sentence` that says the same another way, or
`none` (nothing on it). Each is run by words, by meaning and by both, with the words search.py matches (the
SQL functions of migration 0053), its query instruction, its `FLOOR` and its weights.

Per kind: recall in the first ten, mean reciprocal rank of the first right report, and the mean number of
results (for `none`, every result is a wrong one). `--db` is any Postgres; what is made there is rolled back.
"""

from __future__ import annotations

import argparse
import asyncio
import importlib
import json
import os
import platform
import statistics
from datetime import UTC, datetime
from pathlib import Path

import psycopg

from .. import embed, search

REPO = Path(__file__).resolve().parents[5]
FIELDS = ("summary", "hazard", "asset_type", "asset_id", "circuit")


def load(path: Path) -> list[dict]:
    return [json.loads(x) for x in path.read_text().splitlines() if x.strip()]


def by_words(db: str, reports: list[dict], queries: list[dict]) -> list[list[str]]:
    with psycopg.connect(db) as c:
        if c.execute("SELECT to_regprocedure('app.search_vector(text)')").fetchone()[0] is None:
            sql = importlib.import_module("fieldvoice_api.migrations.versions.0053_search").SQL
            c.execute("CREATE SCHEMA IF NOT EXISTS app")
            c.execute(sql[:sql.index("ALTER TABLE")])
        c.execute("CREATE TEMP TABLE d (id text, v tsvector) ON COMMIT DROP")
        for r in reports:
            c.execute("INSERT INTO d VALUES (%s, app.search_vector(%s))",
                      (r["id"], " . ".join([*(r[k] for k in FIELDS if r.get(k)), r["text"]])))
        out = [[x[0] for x in c.execute(f"SELECT id FROM d, (SELECT {search.STRICT} AS q) q WHERE v @@ q.q "
                                       "ORDER BY ts_rank(v, q.q) DESC, id", {"q": q["q"]}).fetchall()] for q in queries]
        c.rollback()
    return out


async def by_meaning(url: str, model: str, reports: list[dict], queries: list[dict]) -> list[list[tuple[str, float]]]:
    e = embed.LlamaEmbedder(url, model, timeout_s=60)

    async def vectors(texts: list[str]) -> list[list[float]]:
        return [v for i in range(0, len(texts), 16) for v in await e.embed(texts[i:i + 16])]
    docs = await vectors([r["text"] for r in reports])
    asked = await vectors([embed.query_text("search", q["q"]) for q in queries])
    return [sorted(((r["id"], embed.cosine(v, d)) for r, d in zip(reports, docs)), key=lambda x: -x[1]) for v in asked]


def score(queries: list[dict], found: list[list[str]]) -> dict[str, dict[str, float]]:
    kinds: dict[str, list[tuple[float, float, int]]] = {}
    for q, ids in zip(queries, found):
        want = set(q["want"])
        recall = len(want & set(ids[:10])) / min(len(want), 10) if want else 0
        first = next((1 / (n + 1) for n, i in enumerate(ids) if i in want), 0)
        kinds.setdefault(q["kind"], []).append((recall, first, len(ids)))
    mean = lambda rows, n: round(statistics.mean(r[n] for r in rows), 2)  # noqa: E731
    return {k: {"queries": len(v), "results": mean(v, 2)} | ({} if k == "none" else {"recall_at_10": mean(v, 0), "mrr": mean(v, 1)})
            for k, v in kinds.items()}


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="fieldvoice-search-eval", description=__doc__.split("\n\n")[0])
    ap.add_argument("--db", required=True, help="any Postgres; nothing is kept in it")
    ap.add_argument("--url", default=os.environ.get("FV_EMBED_URL"))
    ap.add_argument("--model", default=os.environ.get("FV_EMBED_MODEL", "qwen3-embedding-0.6b"))
    ap.add_argument("--dir", type=Path, default=REPO / "evals" / "search")
    ap.add_argument("--out", type=Path, default=REPO / "evals" / "search" / "result.json")
    a = ap.parse_args(argv)
    if not a.url:
        ap.error("--url (or FV_EMBED_URL) is needed: an OpenAI-compatible base URL, e.g. http://127.0.0.1:18095/v1")
    reports, queries = load(a.dir / "reports.jsonl"), load(a.dir / "queries.jsonl")
    words = by_words(a.db, reports, queries)
    near = asyncio.run(by_meaning(a.url, a.model, reports, queries))
    meaning = [[i for i, s in row if s >= search.FLOOR][:search.K_MEANING] for row in near]
    both = [[k for k, _ in search.fuse({"words": w, "meaning": m})] for w, m in zip(words, meaning)]
    result = {
        "model": a.model, "reports": len(reports), "synthetic": True, "floor": search.FLOOR,
        "weights": {k: search.WEIGHT[k] for k in ("words", "meaning")},
        "words": score(queries, words), "meaning": score(queries, meaning), "both": score(queries, both),
        "missed": [{"q": q["q"], "missing": sorted(set(q["want"]) - set(f[:10]))} for q, f in zip(queries, both)
                   if set(q["want"]) - set(f[:10])],
        "client": f"{platform.system()} {platform.machine()}",
        "measured_at": datetime.now(UTC).isoformat(timespec="seconds"),
    }
    a.out.write_text(json.dumps(result, indent=2) + "\n")
    print(json.dumps({k: result[k] for k in ("words", "meaning", "both")}, indent=1))
    return 0
