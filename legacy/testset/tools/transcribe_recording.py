"""Transcribes every clip of one split recording with the draft-2 settings, in order."""
import json, sys
from pathlib import Path
import numpy as np
sys.path.insert(0, str(Path(__file__).resolve().parent))
from drafts_v2 import load, louder, transcribe

folder = Path(sys.argv[1])
m = json.loads((folder / "manifest.json").read_text())
out = [f"# {m['source']}  ({m['duration_seconds']:.0f}s)", ""]
for c in m["clips"]:
    a = load(folder / c["file"])
    db = 20 * np.log10(np.sqrt(np.mean(a ** 2)) + 1e-9)
    text, how = transcribe(louder(a)) if c["duration"] >= 0.8 else ("", "too short")
    m_, s_ = divmod(int(c["start"]), 60)
    line = f"[{m_:02d}:{s_:02d}] {c['speaker']}: {text}   ({db:.0f} dBFS, {how})"
    print(line, flush=True); out.append(line)
dest = Path(sys.argv[2])
dest.write_text("\n".join(out) + "\n")
print(f"\nWrote {dest}")
