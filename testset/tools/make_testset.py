"""Picks ~20 clips from testset/work and writes Whisper drafts into testset/references.txt."""
import json, shutil, sys
from pathlib import Path

import mlx_whisper

T = Path(__file__).resolve().parent.parent
MIN_S, MAX_S = 5.0, 15.0

TOTAL = 20
pools = []
for manifest in sorted(T.glob("work/*/*/manifest.json")):
    m = json.loads(manifest.read_text())
    ok = [c for c in m["clips"] if MIN_S <= c["duration"] <= MAX_S and c["speaker"] != "Unknown"]
    # Order each recording's clips so taking from the front spreads through time and speakers.
    order, seen = [], set()
    for k in range(len(ok)):
        idx = int((k * 0.618034 % 1) * len(ok))
        while ok[idx]["file"] in seen:
            idx = (idx + 1) % len(ok)
        seen.add(ok[idx]["file"]); order.append(ok[idx])
    pools.append([(manifest.parent, m["source"], c) for c in order])

picked = []
while len(picked) < TOTAL and any(pools):  # round-robin across recordings
    for pool in pools:
        if pool and len(picked) < TOTAL:
            picked.append(pool.pop(0))
picked.sort(key=lambda x: (x[1], x[2]["start"]))

clips = T / "clips"
shutil.rmtree(clips, ignore_errors=True)
clips.mkdir()
lines = ["# Correct each draft so it says exactly what was spoken.",
         "# - Kannada in Kannada script, English words in English (e.g. 'ನಲವತ್ತು bags Friday ಒಳಗೆ ಬೇಕು').",
         "# - Write amounts exactly as said, in words or digits, e.g. 'ಹನ್ನೆರಡು ನೂರ ಐವತ್ತು' or '1250'.",
         "# - Can't make something out? Write [unclear]. Clip has no real speech? Write [none].",
         "# - Edit only the text under each ### line. Lines starting with # are ignored.", ""]
for n, (folder, source, c) in enumerate(picked, 1):
    name = f"{n:02d}_{Path(c['file']).name}"
    shutil.copy2(folder / c["file"], clips / name)
    r = mlx_whisper.transcribe(str(clips / name), path_or_hf_repo="mlx-community/whisper-large-v3-mlx",
                               language="kn", condition_on_previous_text=False)
    text = r["text"].strip()
    print(f"{name}: {text[:70]}", flush=True)
    lines += [f"### {name}   ({c['duration']:.1f}s, {c['speaker']}, from {source} at {c['start']:.0f}s)", text, ""]
(T / "references.txt").write_text("\n".join(lines))
print(f"\n{len(picked)} clips -> {clips}")
