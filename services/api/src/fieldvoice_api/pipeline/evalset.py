"""`fieldvoice-stt-eval`: word error rate of a local speech model on a labelled set (plan 2.4's CI gate).

    fieldvoice-stt-eval --model DIR [--mode online|offline] [--set evals/stt/set.jsonl] [--hotwords FILE]
                        [--out evals/stt/result.json]
    fieldvoice-stt-eval --hypotheses FILE --engine NAME [--set ...] [--out ...]

The second form scores an engine that doesn't run in process (whisper.cpp, T7.4's bake-off): FILE is JSON
lines `{"id", "text", "decode_s"}` the engine's own runner wrote.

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

from .accuracy import wer, wer_written
from .stt import SherpaEngine, decode_flac


def run(model: str, mode: str, set_path: Path, hotwords: list[str], threads: int = 2) -> dict:
    engine = SherpaEngine(model, mode=mode, threads=threads)
    heard = []
    for item in _items(set_path):
        pcm = decode_flac([(set_path.parent / item["audio"]).read_bytes()])
        t0 = time.perf_counter()
        t = engine.transcribe(pcm, hotwords)
        heard.append((item, t.text, time.perf_counter() - t0, t.audio_ms))
    return score(set_path, engine.name, mode, len(hotwords), heard,
                 f"{platform.system()} {platform.machine()}, CPU, {threads} threads")


def run_hypotheses(set_path: Path, hyp_path: Path, engine: str, machine: str) -> dict:
    """Scores another engine's output for the set: `hyp_path` holds `{"id", "text", "decode_s"}` lines."""
    hyps = {h["id"]: h for h in map(json.loads, filter(str.strip, hyp_path.read_text().splitlines()))}
    heard = []
    for item in _items(set_path):
        h = hyps.get(item["id"], {"text": "", "decode_s": 0.0})
        pcm = decode_flac([(set_path.parent / item["audio"]).read_bytes()])
        heard.append((item, h["text"], float(h.get("decode_s") or 0.0), len(pcm) * 1000 // 16000))
    return score(set_path, engine, "offline", 0, heard, machine)


def _items(set_path: Path) -> list[dict]:
    return [json.loads(line) for line in set_path.read_text().splitlines() if line.strip()]


def score(set_path: Path, engine: str, mode: str, hotwords: int, heard: list, machine: str) -> dict:
    """`heard`: (set item, hypothesis, decode seconds, audio ms) per clip. `wer` is over spoken-form words
    (the CI gate's figure); `wer_written` forgives number formatting ("P-1001" for "p one zero zero one"),
    so engines that write numbers can be compared with ones that spell them out."""
    clips, errors, errors_w, ref_words, ref_w, audio_ms, elapsed = [], 0, 0, 0, 0, 0, 0.0
    for item, text, secs, ms in heard:
        e, n = wer(item["text"], text)
        ew, nw = wer_written(item["text"], text)
        clips.append({"id": item["id"], "errors": e, "ref_words": n, "errors_written": ew, "hypothesis": text})
        errors, errors_w, ref_words, ref_w = errors + e, errors_w + ew, ref_words + n, ref_w + nw
        audio_ms, elapsed = audio_ms + ms, elapsed + secs
    return {
        "set": set_path.name, "set_sha256": hashlib.sha256(set_path.read_bytes()).hexdigest(),
        "engine": engine, "mode": mode, "hotwords": hotwords, "clips": len(clips),
        "ref_words": ref_words, "errors": errors, "wer": round(errors / ref_words, 4) if ref_words else None,
        "wer_written": round(errors_w / ref_w, 4) if ref_w else None,
        "audio_s": round(audio_ms / 1000, 1), "decode_s": round(elapsed, 2),
        "real_time_factor": round(elapsed / (audio_ms / 1000), 3) if audio_ms else None,
        "machine": machine, "measured_at": datetime.now(UTC).strftime("%Y-%m-%d"), "per_clip": clips,
    }


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="fieldvoice-stt-eval", description=__doc__.split("\n\n")[0])
    ap.add_argument("--model", help="a sherpa-onnx model directory")
    ap.add_argument("--hypotheses", type=Path, help="score another engine's output instead (JSON lines)")
    ap.add_argument("--engine", help="with --hypotheses: the engine's name")
    ap.add_argument("--machine", default=f"{platform.system()} {platform.machine()}",
                    help="with --hypotheses: where it ran")
    ap.add_argument("--mode", default="offline", choices=["online", "offline"])
    ap.add_argument("--set", default="evals/stt/set.jsonl", type=Path)
    ap.add_argument("--hotwords", type=Path, help="one phrase per line")
    ap.add_argument("--threads", type=int, default=2)
    ap.add_argument("--out", type=Path)
    a = ap.parse_args(argv)
    if (a.model is None) == (a.hypotheses is None) or (a.hypotheses is not None and not a.engine):
        ap.error("give --model, or --hypotheses with --engine")
    if a.hypotheses is not None:
        result = run_hypotheses(a.set, a.hypotheses, a.engine, a.machine)
    else:
        hot = [x.strip() for x in a.hotwords.read_text().splitlines() if x.strip()] if a.hotwords else []
        result = run(a.model, a.mode, a.set, hot, a.threads)
    text = json.dumps(result, indent=2) + "\n"
    if a.out:
        a.out.write_text(text)
    sys.stdout.write(text)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
