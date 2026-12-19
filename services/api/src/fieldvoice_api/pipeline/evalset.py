"""`fieldvoice-stt-eval`: word error rate of a local speech model on a labelled set (plan 2.4's CI gate).

    fieldvoice-stt-eval --model DIR [--mode online|offline] [--set evals/stt/set.jsonl] [--hotwords FILE]
                        [--out evals/stt/result.json]

The set is JSON lines: `{"id", "audio" (relative to the set file), "text" (the reference)}`. The result
names the engine, the set's digest, the machine and the figures; `tools/wer-gate.py` compares it with
`evals/stt/baseline.json` in CI and fails on a regression of more than 1 point. CI has no models, so the
result is produced where the model is (a developer box, the appliance) and committed with the change
that moves it: a model swap, a decoding change, new boost terms.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import platform
import sys
import time
from datetime import UTC, datetime
from pathlib import Path

from .accuracy import wer
from .stt import SherpaEngine, decode_flac


def run(model: str, mode: str, set_path: Path, hotwords: list[str], threads: int = 2) -> dict:
    engine = SherpaEngine(model, mode=mode, threads=threads)
    lines = [json.loads(line) for line in set_path.read_text().splitlines() if line.strip()]
    clips, errors, ref_words, audio_ms, elapsed = [], 0, 0, 0, 0.0
    for item in lines:
        pcm = decode_flac([(set_path.parent / item["audio"]).read_bytes()])
        t0 = time.perf_counter()
        t = engine.transcribe(pcm, hotwords)
        elapsed += time.perf_counter() - t0
        e, n = wer(item["text"], t.text)
        clips.append({"id": item["id"], "errors": e, "ref_words": n, "hypothesis": t.text})
        errors, ref_words, audio_ms = errors + e, ref_words + n, audio_ms + t.audio_ms
    return {
        "set": set_path.name, "set_sha256": hashlib.sha256(set_path.read_bytes()).hexdigest(),
        "engine": engine.name, "mode": mode, "hotwords": len(hotwords), "clips": len(clips),
        "ref_words": ref_words, "errors": errors, "wer": round(errors / ref_words, 4) if ref_words else None,
        "audio_s": round(audio_ms / 1000, 1), "decode_s": round(elapsed, 2),
        "real_time_factor": round(elapsed / (audio_ms / 1000), 3) if audio_ms else None,
        "machine": f"{platform.system()} {platform.machine()}, CPU, {threads} threads",
        "measured_at": datetime.now(UTC).strftime("%Y-%m-%d"), "per_clip": clips,
    }


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="fieldvoice-stt-eval", description=__doc__.split("\n\n")[0])
    ap.add_argument("--model", required=True)
    ap.add_argument("--mode", default="offline", choices=["online", "offline"])
    ap.add_argument("--set", default="evals/stt/set.jsonl", type=Path)
    ap.add_argument("--hotwords", type=Path, help="one phrase per line")
    ap.add_argument("--threads", type=int, default=2)
    ap.add_argument("--out", type=Path)
    a = ap.parse_args(argv)
    hot = [x.strip() for x in a.hotwords.read_text().splitlines() if x.strip()] if a.hotwords else []
    result = run(a.model, a.mode, a.set, hot, a.threads)
    text = json.dumps(result, indent=2) + "\n"
    if a.out:
        a.out.write_text(text)
    sys.stdout.write(text)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
