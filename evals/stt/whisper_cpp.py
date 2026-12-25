"""Hypotheses from whisper.cpp for `fieldvoice-stt-eval --hypotheses` (Rscribe T7.4's bake-off).

    python3 whisper_cpp.py --model ~/models/stt/ggml-large-v3-turbo.bin --set set.jsonl --out hyp.jsonl

Runs `whisper-cli` (Homebrew `whisper-cpp`, Metal on Apple Silicon) once per clip. `decode_s` is
whisper.cpp's own total time minus its model load, so loading the model for every clip isn't counted."""

import argparse
import json
import re
import subprocess
from pathlib import Path


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", required=True)
    ap.add_argument("--set", type=Path, default=Path(__file__).parent / "set.jsonl")
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--threads", type=int, default=4)
    a = ap.parse_args()
    lines = []
    for item in map(json.loads, filter(str.strip, a.set.read_text().splitlines())):
        p = subprocess.run(["whisper-cli", "-m", a.model, "-f", str(a.set.parent / item["audio"]), "-l", "en",
                            "-nt", "-t", str(a.threads)], capture_output=True, text=True, check=True)
        ms = {k: float(v) for k, v in re.findall(r"(\w+) time =\s+([\d.]+) ms", p.stderr)}
        lines.append(json.dumps({"id": item["id"], "text": " ".join(p.stdout.split()),
                                 "decode_s": round((ms.get("total", 0) - ms.get("load", 0)) / 1000, 3)}))
    a.out.write_text("\n".join(lines) + "\n")


if __name__ == "__main__":
    main()
