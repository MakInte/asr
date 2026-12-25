"""`fieldvoice-digest-eval`: the digest's AI wording (digestdraft.py), measured (evals/digest).

    fieldvoice-digest-eval quality --url http://127.0.0.1:18091/v1 --model NAME [--n 40] [--out result.json]
    fieldvoice-digest-eval load    --url ... --model NAME [--rate 12] [--reports 30] [--every 15]

`quality` words made-up digests (a fixed seed) and counts the sentences the checks drop, and the attention lines a
draft leaves out. `load` sends extraction requests (evals/extract cases) at a steady rate, one at a time as the worker does,
three ways: alone; with drafts in the same queue behind waiting reports (as shipped); with drafts beside them.
"""

from __future__ import annotations

import argparse
import asyncio
import json
import random
import statistics
import time
from datetime import datetime, timedelta, timezone
from pathlib import Path

from .. import attention, digestdraft, situation
from .extract import LlmExtractor, Vocabulary
from .extract_eval import load_cases

NOW = datetime(2026, 12, 24, 12, 0, tzinfo=timezone.utc)
CREWS = ("Crew 6", "Line Crew 12", "Tree Crew B", "Harbor East", "Crew 3")
FEEDERS = ("CKT-14A", "Feeder 7", "Harbor Tie 2", "CKT-22")


def made_up(rng: random.Random) -> list[dict]:
    """One storm's digest lines, by the real rules over random faults."""
    ago = lambda top: NOW - timedelta(minutes=rng.randint(1, top))   # noqa: E731
    faults = []
    for i in range(rng.choice((0, 1, 3, 8, 20, 45))):
        crew = rng.choice(CREWS) if rng.random() < .6 else None
        order = f"wo_{crew}_{rng.randint(1, 3)}" if crew else None
        circuit = rng.choice(FEEDERS) if rng.random() < .7 else None
        at = ago(900)
        faults.append({"id": f"flg_{i:032x}", "severity": rng.choice(situation.SEVERITIES), "hazard_type": "wire_down",
                       "status": "assigned" if crew else "reported", "created_at": at, "updated_at": at,
                       "lon": -71 + rng.random() / 5, "lat": 42 + rng.random() / 5, "asset_id": None,
                       "work_order_id": order, "order_status": "assigned" if crew else None, "crew_id": crew,
                       "crew_name": crew, "etr": NOW + timedelta(minutes=rng.randint(-200, 400)) if crew and rng.random() < .6 else None,
                       "circuit": {"id": circuit, "name": circuit} if circuit else None})
    limits = attention.Limits()
    items = []
    stale = [f for f in faults if not f["crew_id"] and f["severity"] in ("critical", "high") and NOW - f["created_at"] > timedelta(minutes=30)]
    late = [f for f in faults if f["etr"] and f["etr"] < NOW]
    quiet = [f for f in faults if f["crew_id"] and NOW - f["created_at"] > timedelta(hours=2) and rng.random() < .25]
    for rule, rows in (("unassigned", stale), ("etr_overdue", late), ("crew_silent", quiet)):
        items += [{"rule": rule, "since": f["etr"] if rule == "etr_overdue" else f["created_at"], "faults": [f],
                   "crew": {"name": f["crew_name"]} if f["crew_id"] else None, "circuit": f["circuit"]} for f in rows]
    changed = [{**f, "fixed_at": None, "status_at": None} for f in faults if f["created_at"] >= NOW - timedelta(hours=12)]
    for i in range(rng.choice((0, 2, 9))):
        at = ago(700)
        changed.append({"id": f"flg_{1000 + i:032x}", "severity": rng.choice(situation.SEVERITIES), "created_at": at - timedelta(hours=9),
                        "status": rng.choice(("remediated", "verified", "duplicate")), "fixed_at": at, "status_at": at})
    reports = [{"id": f"rpt_{i:032x}", "severity": "high", "urgent": rng.random() < .15, "created_at": ago(1000),
                "review_state": rng.choice(("pending_review", "confirmed"))} for i in range(rng.choice((0, 1, 6, 30)))]
    alerts = [{"id": f"alr_{i}", "alert_type": rng.choice(("roadblock", "flooding"))} for i in range(rng.choice((0, 0, 1, 4)))]
    return situation.build(faults, items, changed, [], reports, alerts, limits, NOW, NOW - timedelta(hours=12))


def pct(xs: list[float], p: float) -> float:
    return round(sorted(xs)[min(len(xs) - 1, int(len(xs) * p))], 2)


async def quality(writer: digestdraft.LlmWriter, n: int, seed: int) -> dict:
    rng, rows = random.Random(seed), []
    for i in range(n):
        lines = made_up(rng)
        t = time.monotonic()
        try:
            good, dropped = digestdraft.check(await asyncio.to_thread(writer._call, lines), lines)   # before `complete`
        except digestdraft.WriterUnavailable as e:
            good, dropped = [], [str(e)]
        used = {k for s in good for k in s["lines"]}
        rows.append({"seconds": round(time.monotonic() - t, 2), "facts": [ln["text"] for ln in lines],
                     "sentences": good, "dropped": dropped,
                     "attention": sum(ln["section"] == "attention" for ln in lines),
                     "attention_missed": [ln["key"] for ln in lines if ln["section"] == "attention" and ln["key"] not in used]})
    kept, lost = sum(len(r["sentences"]) for r in rows), sum(len(r["dropped"]) for r in rows)
    secs = [r["seconds"] for r in rows]
    return {"digests": n, "seed": seed, "sentences_kept": kept, "sentences_dropped": lost, "empty_drafts": sum(not r["sentences"] for r in rows),
            "attention_lines": sum(r["attention"] for r in rows),
            "attention_missed": sum(len(r["attention_missed"]) for r in rows),
            "seconds": {"p50": pct(secs, .5), "p95": pct(secs, .95), "max": max(secs)}, "rows": rows}


async def one_load(url: str, model: str, cases: list[tuple[str, Vocabulary]], gap_s: float, every_s: float | None, beside: bool) -> dict:
    """Extraction times from arrival to answer. Reports wait for one worker; so does a draft unless `beside`."""
    extractor, writer = LlmExtractor(url, model), digestdraft.LlmWriter(url, model)
    rng = random.Random(3)
    digests = [d for d in (made_up(rng) for _ in range(40)) if len(d) > 5]
    waiting: list[tuple[float, tuple[str, Vocabulary]]] = []
    times, drafts, done = [], [], asyncio.Event()
    start = time.monotonic()

    async def arrivals() -> None:
        for i, case in enumerate(cases):
            await asyncio.sleep(max(0, start + i * gap_s - time.monotonic()))
            waiting.append((time.monotonic(), case))

    async def draft() -> None:
        t = time.monotonic()
        await writer.write(digests[len(drafts) % len(digests)])
        drafts.append(time.monotonic() - t)

    async def beside_loop() -> None:
        while not done.is_set():
            await draft()
            await asyncio.sleep(every_s or 0)

    async def worker() -> None:
        due = time.monotonic()
        while len(times) < len(cases):
            if waiting:
                at, (text, vocab) = waiting.pop(0)
                await extractor.extract(text, vocab)
                times.append(time.monotonic() - at)
            elif every_s is not None and not beside and time.monotonic() >= due:
                await draft()
                due = time.monotonic() + every_s
            else:
                await asyncio.sleep(.02)
        done.set()

    jobs = [arrivals(), worker()] + ([beside_loop()] if beside else [])
    await asyncio.gather(*jobs)
    return {"p50": pct(times, .5), "p95": pct(times, .95), "max": round(max(times), 2), "mean": round(statistics.mean(times), 2),
            "drafts": len(drafts), "draft_p50": pct(drafts, .5) if drafts else None}


async def load(url: str, model: str, cases_dir: Path, rates: list[int], reports: int, every: float) -> list[dict]:
    raw, vocabs, _ = load_cases(cases_dir)
    known = [(c["text"], vocabs[c["vocab"]]) for c in raw]
    out = []
    for rate in rates:
        some = [known[i % len(known)] for i in range(reports)]
        for name, every_s, beside in (("alone", None, False), ("queued", every, False), ("beside", every, True)):
            out.append({"rate_per_min": rate, "drafting": name, **await one_load(url, model, some, 60 / rate, every_s, beside)})
            print(json.dumps(out[-1]), flush=True)
    return out


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("what", choices=("quality", "load"))
    ap.add_argument("--url", required=True)
    ap.add_argument("--model", required=True)
    ap.add_argument("--n", type=int, default=40)
    ap.add_argument("--seed", type=int, default=7, help="which made-up digests")
    ap.add_argument("--rate", type=int, action="append", help="reports a minute; repeat for several")
    ap.add_argument("--reports", type=int, default=30)
    ap.add_argument("--every", type=float, default=0, help="seconds between one draft's end and the next")
    ap.add_argument("--cases", type=Path, default=Path("../../evals/extract/cases"))
    ap.add_argument("--out", type=Path)
    a = ap.parse_args(argv)
    if a.what == "quality":
        result = asyncio.run(quality(digestdraft.LlmWriter(a.url, a.model), a.n, a.seed))
        print(json.dumps({k: v for k, v in result.items() if k != "rows"}))
        for r in result["rows"]:
            for d in r["dropped"]:
                print("dropped:", d)
    else:
        result = asyncio.run(load(a.url, a.model, a.cases, a.rate or [6, 12], a.reports, a.every))
    if a.out:
        a.out.write_text(json.dumps(result, indent=1, ensure_ascii=False) + "\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
