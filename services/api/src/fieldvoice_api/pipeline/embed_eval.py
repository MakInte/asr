"""`fieldvoice-embed-eval`: what the embedding model makes of the labelled report pairs (Rscribe T7.25).

    fieldvoice-embed-eval [--url URL --model NAME] [--cases evals/extract/cases]
                          [--pairs evals/extract/pairs.jsonl] [--out evals/embed/result.json]

It embeds every eval report's text as fault linking does (a document, no instruction; `embed.fit` to 1024
dimensions) and records:
* the cosine similarity of each labelled pair (`pairs.jsonl`: duplicate, related, unrelated). Fault linking's
  test scores the pairs with these (tests/test_linking.py), so the lift it gives can't flip a label;
* the background: the similarity of every pair of eval reports, as quantiles. `linking.SIM_FLOOR` sits at
  its 90th percentile;
* latency per call of one report, p50 and p95, and the vector size the server gives.

The endpoint is any OpenAI-compatible `/v1/embeddings` (`--url`, or `FV_EMBED_URL` and `FV_EMBED_MODEL`):
llama.cpp's llama-server with `--embedding --pooling last` on the GGUF file. Every input is synthetic.
"""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import platform
import statistics
import time
import urllib.request
from datetime import UTC, datetime
from pathlib import Path

from ..embed import LlamaEmbedder, cosine
from .extract_eval import load_cases

REPO = Path(__file__).resolve().parents[5]


def native_dim(url: str, model: str) -> int:
    """The size of the vector the server gives, before `fit` cuts it."""
    req = urllib.request.Request(url, data=json.dumps({"model": model, "input": ["dimension probe"]}).encode(),
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=60) as r:  # noqa: S310 (local URL only)
        return len(json.load(r)["data"][0]["embedding"])


def quantiles(xs: list[float]) -> dict[str, float]:
    xs = sorted(xs)
    at = lambda q: round(xs[min(len(xs) - 1, int(q * len(xs)))], 3)  # noqa: E731
    return {"min": round(xs[0], 3), "p50": at(0.5), "p90": at(0.9), "p99": at(0.99), "max": round(xs[-1], 3)}


async def run(url: str, model: str, cases_dir: Path, pairs_file: Path) -> dict:
    cases, _, _ = load_cases(cases_dir)
    by_id = {c["id"]: c for c in cases}
    e = LlamaEmbedder(url, model, timeout_s=60)
    native = await asyncio.to_thread(native_dim, e.url, model)
    vecs, lat = {}, []
    for c in cases:
        t0 = time.perf_counter()
        (vecs[c["id"]],) = await e.embed([c["text"]])
        lat.append((time.perf_counter() - t0) * 1000)
    pairs = [json.loads(x) for x in pairs_file.read_text().splitlines() if x.strip()]
    ids = sorted(vecs)
    background = [cosine(vecs[a], vecs[b]) for i, a in enumerate(ids) for b in ids[i + 1:]]
    lat.sort()
    return {
        "model": model, "native_dim": native, "stored_dim": len(next(iter(vecs.values()))),
        "cases": len(by_id), "synthetic": True,
        "pairs": [{**p, "cosine": round(cosine(vecs[p["a"]], vecs[p["b"]]), 3)} for p in pairs],
        "background": {"pairs": len(background), **quantiles(background)},
        "latency_ms": {"p50": round(statistics.median(lat), 1), "p95": round(lat[int(0.95 * (len(lat) - 1))], 1)},
        "host": f"{platform.system()} {platform.machine()}",
        "measured_at": datetime.now(UTC).isoformat(timespec="seconds"),
    }


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="fieldvoice-embed-eval", description=__doc__.split("\n\n")[0])
    ap.add_argument("--url", default=os.environ.get("FV_EMBED_URL"))
    ap.add_argument("--model", default=os.environ.get("FV_EMBED_MODEL", "qwen3-embedding-0.6b"))
    ap.add_argument("--cases", type=Path, default=REPO / "evals" / "extract" / "cases")
    ap.add_argument("--pairs", type=Path, default=REPO / "evals" / "extract" / "pairs.jsonl")
    ap.add_argument("--out", type=Path, default=REPO / "evals" / "embed" / "result.json")
    a = ap.parse_args(argv)
    if not a.url:
        ap.error("--url (or FV_EMBED_URL) is needed: an OpenAI-compatible base URL, e.g. http://127.0.0.1:8081/v1")
    result = asyncio.run(run(a.url, a.model, a.cases, a.pairs))
    a.out.parent.mkdir(parents=True, exist_ok=True)
    a.out.write_text(json.dumps(result, indent=2) + "\n")
    print(json.dumps({k: result[k] for k in ("model", "native_dim", "background", "latency_ms")}))
    return 0
