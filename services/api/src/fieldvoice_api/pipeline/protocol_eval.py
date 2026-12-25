"""`fieldvoice-protocol-eval`: how well protocol retrieval finds and quotes the right procedure (Rscribe T7.26).

    fieldvoice-protocol-eval [--embed-url URL --embed-model NAME] [--llm-url URL --llm-model NAME]
                             [--guides evals/protocols/guides] [--cases evals/protocols/cases.jsonl]
                             [--k 8] [--out evals/protocols/result.json]

The guides (Markdown) are cut and embedded as the server does (`protocols.chunks`, `embed.chunk_text`), held
in memory, and each case is run the server's way:

* a report case's query is `protocols.report_query` of its summary, hazard and asset type; a question's is
  the question. Both are embedded with the `protocol` instruction and the `k` nearest chunks taken;
* retrieval: the rank of the first chunk in one of the case's expected sections (the end of the section
  path), as hit@1, hit@3, hit@k and MRR over the cases that have one;
* with `--llm-url`, the model then quotes (`cite` for reports, `ask` for questions) and `protocols.check`
  keeps what is really there. Recorded: how many of the model's quotes the check kept (quote validity before
  the check), that every kept quote is the guide's text at its offset (after the check: must be 1.0), the
  share of kept quotes in an expected section, how many cases got one, and for questions with no expected
  section (out of scope) how many were refused, i.e. not covered.

Every guide and case is synthetic (evals/protocols). The endpoints are OpenAI-compatible llama-servers.
"""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import platform
import statistics
import time
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

from .. import embed, protocols

REPO = Path(__file__).resolve().parents[5]


def load_guides(directory: Path) -> list[dict[str, Any]]:
    """Each guide: id (the file name), title (its first `#` line), text, chunks."""
    out = []
    for f in sorted(directory.glob("*.md")):
        text = f.read_text().replace("\r\n", "\n")
        title = next((ln[2:].strip() for ln in text.splitlines() if ln.startswith("# ")), f.stem)
        out.append({"id": f.stem, "title": title, "text": text, "chunks": protocols.chunks(text, markdown=True)})
    return out


def query_of(case: dict[str, Any]) -> str:
    if case["kind"] == "report":
        return protocols.report_query({"title": "", "fields": {
            "summary": case["summary"], "hazard": case.get("hazard"), "asset_type": case.get("asset_type")}})
    return case["text"]


def in_expected(section_path: str, expect: list[str]) -> bool:
    return any(section_path == e or section_path.endswith(" > " + e) for e in expect)


async def run(embedder, citer, guides: list[dict], cases: list[dict], k: int = protocols.K) -> dict[str, Any]:
    pool = [(g, c) for g in guides for c in g["chunks"]]
    docs = [embed.chunk_text(g["title"], c.section_path, c.text) for g, c in pool]
    vecs: list[list[float]] = []
    for i in range(0, len(docs), 16):
        vecs += await embedder.embed(docs[i:i + 16])
    texts = {g["id"]: g["text"] for g in guides}
    rows, lat_retrieve, lat_model = [], [], []
    for case in cases:
        q = query_of(case)
        t0 = time.perf_counter()
        (qv,) = await embedder.embed([embed.query_text("protocol", q)])
        lat_retrieve.append((time.perf_counter() - t0) * 1000)
        ranked = sorted(range(len(pool)), key=lambda i: -embed.cosine(qv, vecs[i]))[:k]
        found = [protocols.Found(f"c{n + 1}", f"{pool[i][0]['id']}#{pool[i][1].seq}", pool[i][0]["id"],
                                 pool[i][0]["title"], 1, pool[i][1].section_path, pool[i][1].char_start,
                                 pool[i][1].text, embed.cosine(qv, vecs[i])) for n, i in enumerate(ranked)]
        rank = next((n + 1 for n, f in enumerate(found) if in_expected(f.section_path, case["expect"])), None)
        row: dict[str, Any] = {"id": case["id"], "kind": case["kind"], "outside": not case["expect"], "rank": rank,
                               "top": [f.section_path.rsplit(" > ", 1)[-1] for f in found[:3]]}
        if citer is not None:
            t0 = time.perf_counter()
            if case["kind"] == "report":
                answer, raw = None, await citer.cite(q, found)
            else:
                answer, raw = await citer.ask(q, found)
            lat_model.append((time.perf_counter() - t0) * 1000)
            kept, dropped = protocols.check(raw, found)
            row.update({
                "raw": len(raw), "kept": len(kept), "dropped": dropped,
                "literal": sum(texts[r["guide_id"]][r["offset"]:r["offset"] + r["length"]] == r["quote"]
                               for r in kept),
                "relevant": sum(in_expected(r["section"], case["expect"]) for r in kept),
                "covered": case["kind"] == "report" or bool(answer and answer.strip() and kept),
                "answer": answer, "quotes": [r["quote"] for r in kept]})
        rows.append(row)
    return summarise(rows, k) | {
        "k": k, "guides": len(guides), "chunks": len(pool), "cases": rows,
        "latency_ms": {"retrieve_p50": _p(lat_retrieve, 0.5), "retrieve_p95": _p(lat_retrieve, 0.95),
                       **({"model_p50": _p(lat_model, 0.5), "model_p95": _p(lat_model, 0.95)} if lat_model else {})}}


def _p(xs: list[float], q: float) -> float:
    xs = sorted(xs)
    return round(statistics.median(xs) if q == 0.5 else xs[int(q * (len(xs) - 1))], 1)


def summarise(rows: list[dict], k: int) -> dict[str, Any]:
    answerable = [r for r in rows if not r["outside"]]
    ranks = [r["rank"] for r in answerable]
    out: dict[str, Any] = {"retrieval": {
        "cases": len(answerable),
        "hit@1": _share(sum(1 for x in ranks if x == 1), len(ranks)),
        "hit@3": _share(sum(1 for x in ranks if x and x <= 3), len(ranks)),
        f"hit@{k}": _share(sum(1 for x in ranks if x), len(ranks)),
        "mrr": round(sum(1 / x for x in ranks if x) / len(ranks), 3) if ranks else None}}
    if rows and "raw" in rows[0]:
        raw, kept = sum(r["raw"] for r in rows), sum(r["kept"] for r in rows)
        reports = [r for r in rows if r["kind"] == "report"]
        asked = [r for r in answerable if r["kind"] == "question"]
        outside = [r for r in rows if r["outside"]]
        out["model"] = {
            "quotes": raw, "kept": kept,
            "quote_validity_before_check": _share(kept, raw),
            "literal_after_check": _share(sum(r["literal"] for r in rows), kept),
            "kept_in_expected_section": _share(sum(r["relevant"] for r in rows), kept),
            "reports_with_a_right_quote": _share(sum(1 for r in reports if r["relevant"]), len(reports)),
            "questions_answered_with_a_right_quote": _share(
                sum(1 for r in asked if r["covered"] and r["relevant"]), len(asked)),
            "out_of_scope_refused": _share(sum(1 for r in outside if not r["covered"]), len(outside))}
    return out


def _share(n: int, d: int) -> float | None:
    return round(n / d, 3) if d else None


def load_cases(path: Path) -> list[dict]:
    return [json.loads(x) for x in path.read_text().splitlines() if x.strip()]


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="fieldvoice-protocol-eval", description=__doc__.split("\n\n")[0])
    ap.add_argument("--embed-url", default=os.environ.get("FV_EMBED_URL"))
    ap.add_argument("--embed-model", default=os.environ.get("FV_EMBED_MODEL", "qwen3-embedding-0.6b"))
    ap.add_argument("--llm-url", default=os.environ.get("FV_LLM_URL"))
    ap.add_argument("--llm-model", default=os.environ.get("FV_LLM_MODEL", "qwen3-vl-30b-a3b-q4_k_m"))
    ap.add_argument("--guides", type=Path, default=REPO / "evals" / "protocols" / "guides")
    ap.add_argument("--cases", type=Path, default=REPO / "evals" / "protocols" / "cases.jsonl")
    ap.add_argument("--k", type=int, default=protocols.K)
    ap.add_argument("--out", type=Path, default=REPO / "evals" / "protocols" / "result.json")
    a = ap.parse_args(argv)
    if not a.embed_url:
        ap.error("--embed-url (or FV_EMBED_URL) is needed, e.g. http://127.0.0.1:18095/v1")
    embedder = embed.LlamaEmbedder(a.embed_url, a.embed_model, timeout_s=60)
    citer = protocols.LlmCiter(a.llm_url, a.llm_model, timeout_s=180) if a.llm_url else None
    result = asyncio.run(run(embedder, citer, load_guides(a.guides), load_cases(a.cases), a.k))
    result = {"embed_model": a.embed_model, "llm_model": a.llm_model if citer else None, "synthetic": True,
              **result, "host": f"{platform.system()} {platform.machine()}",
              "measured_at": datetime.now(UTC).isoformat(timespec="seconds")}
    a.out.parent.mkdir(parents=True, exist_ok=True)
    a.out.write_text(json.dumps(result, indent=2) + "\n")
    print(json.dumps({k: result[k] for k in ("retrieval", "model", "latency_ms") if k in result}))
    return 0
