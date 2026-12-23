"""`fieldvoice-caption-eval`: what the vision model makes of real field photos (Rscribe T7.28).

    fieldvoice-caption-eval [--url URL --model NAME] [--cases evals/captions/cases.jsonl]
                            [--images evals/captions/images] [--pid PID] [--out evals/captions/result.json]

Each case is a freely licensed Wikimedia Commons photo (`evals/captions/fetch.sh` downloads them; the images
aren't committed) with tags a person chose by looking at it:

* `equipment`: equipment plainly in frame; `equipment_ok`: also there, or arguable (a far-off pole);
* `damage`: what the photo is about (any one of them counts as a hit; `["none_visible"]` for an undamaged
  scene); `damage_ok`: damage that is arguably there too, so naming it isn't a false alarm.

It captions every photo as the `fv:caption` job does (`captions.LlmCaptioner`, the same prompt and schema) and
records, per photo and overall:

* damage hit rate, and false alarms: damage named that is neither expected nor acceptable, and any damage
  named on an undamaged photo;
* equipment recall (of `equipment`) and precision (against `equipment` + `equipment_ok`);
* latency per photo, p50 and p95, and with `--pid` the llama-server's resident memory after the run.

Nothing here reads a tag to decide anything: the numbers say how far a dispatcher can trust the caption shown.
"""

from __future__ import annotations

import argparse
import asyncio
import hashlib
import json
import os
import platform
import statistics
import subprocess
import time
from datetime import UTC, datetime
from pathlib import Path

from ..captions import LlmCaptioner

REPO = Path(__file__).resolve().parents[5]


def load(cases: Path) -> list[dict]:
    return [json.loads(x) for x in cases.read_text().splitlines() if x.strip()]


def score(case: dict, got: dict) -> dict:
    """One photo's numbers. Damage: a hit when any expected tag is named (for an undamaged photo: nothing but
    `none_visible`); a false alarm per tag named that is neither expected nor acceptable."""
    exp_d, ok_d = set(case["damage"]), set(case["damage"]) | set(case.get("damage_ok", []))
    named = set(got["damage"]) - {"none_visible"}
    hit = (not named) if exp_d == {"none_visible"} else bool(named & exp_d)
    exp_e, ok_e = set(case["equipment"]), set(case["equipment"]) | set(case.get("equipment_ok", []))
    seen = set(got["equipment"])
    return {"damage_hit": hit, "damage_false": sorted(named - ok_d),
            "equipment_found": len(seen & exp_e), "equipment_expected": len(exp_e),
            "equipment_named": len(seen), "equipment_wrong": sorted(seen - ok_e)}


def rss_mb(pid: int | None) -> float | None:
    if not pid:
        return None
    out = subprocess.run(["ps", "-o", "rss=", "-p", str(pid)], capture_output=True, text=True, check=False)  # noqa: S603, S607
    return round(int(out.stdout.strip()) / 1024, 0) if out.stdout.strip() else None


async def run(url: str, model: str, cases: list[dict], images: Path, pid: int | None) -> dict:
    c = LlmCaptioner(url, model, timeout_s=300)
    rows, lat = [], []
    for case in cases:
        data = (images / case["file"]).read_bytes()
        if hashlib.sha256(data).hexdigest() != case["sha256"]:
            raise SystemExit(f"{case['file']}: not the photo the labels are for (sha256 differs); run fetch.sh again")
        t0 = time.perf_counter()
        got = await c.caption(data, "image/jpeg")
        ms = (time.perf_counter() - t0) * 1000
        lat.append(ms)
        rows.append({"id": case["id"], "ms": round(ms), **got, **score(case, got)})
        print(f"{case['id']} {ms:6.0f} ms  {got['damage']}  {got['equipment']}  {got['text']}", flush=True)
    damaged = [r for r, k in zip(rows, cases, strict=True) if k["damage"] != ["none_visible"]]
    clean = [r for r, k in zip(rows, cases, strict=True) if k["damage"] == ["none_visible"]]
    found = sum(r["equipment_found"] for r in rows)
    named = sum(r["equipment_named"] for r in rows)
    lat.sort()
    return {
        "model": model, "photos": len(rows), "synthetic": False,
        "source": "Wikimedia Commons, freely licensed; see cases.jsonl for each photo's author and licence",
        "damage": {"hit": sum(r["damage_hit"] for r in damaged), "of_damaged": len(damaged),
                   "clean_kept_clean": sum(r["damage_hit"] for r in clean), "of_clean": len(clean),
                   "false_tags": sum(len(r["damage_false"]) for r in rows)},
        "equipment": {"recall": round(found / max(1, sum(r["equipment_expected"] for r in rows)), 3),
                      "precision": round((named - sum(len(r["equipment_wrong"]) for r in rows)) / max(1, named), 3)},
        "latency_ms": {"p50": round(statistics.median(lat)), "p95": round(lat[int(0.95 * (len(lat) - 1))]),
                       "max": round(lat[-1])},
        "server_rss_mb": rss_mb(pid),
        "rows": rows,
        "host": f"{platform.system()} {platform.machine()}",
        "measured_at": datetime.now(UTC).isoformat(timespec="seconds"),
    }


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="fieldvoice-caption-eval", description=__doc__.split("\n\n")[0])
    ap.add_argument("--url", default=os.environ.get("FV_LLM_URL"))
    ap.add_argument("--model", default=os.environ.get("FV_LLM_MODEL", "qwen3-vl-30b-a3b-q4_k_m"))
    ap.add_argument("--cases", type=Path, default=REPO / "evals" / "captions" / "cases.jsonl")
    ap.add_argument("--images", type=Path, default=REPO / "evals" / "captions" / "images")
    ap.add_argument("--pid", type=int, help="the llama-server's pid, to record its resident memory")
    ap.add_argument("--out", type=Path, default=REPO / "evals" / "captions" / "result.json")
    a = ap.parse_args(argv)
    if not a.url:
        ap.error("--url (or FV_LLM_URL) is needed: an OpenAI-compatible base URL, e.g. http://127.0.0.1:8080/v1")
    result = asyncio.run(run(a.url, a.model, load(a.cases), a.images, a.pid))
    a.out.parent.mkdir(parents=True, exist_ok=True)
    a.out.write_text(json.dumps(result, indent=2, ensure_ascii=False) + "\n")
    print(json.dumps({k: result[k] for k in ("model", "damage", "equipment", "latency_ms", "server_rss_mb")}))
    return 0
