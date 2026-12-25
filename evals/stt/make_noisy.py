"""Noisy copies of the synthetic set (Rscribe T7.4): each clip mixed with brown noise, which is close to the
low rumble in a truck cab, at a fixed signal-to-noise ratio. sox's repeatable mode (-R) makes the same
noise every run, so the files and their digests don't change.

    python3 make_noisy.py            # writes clips-snr10/, clips-snr0/, set-snr10.jsonl, set-snr0.jsonl

Still synthetic speech in synthetic noise: it ranks engines' robustness, it isn't field accuracy."""

import json
import math
import re
import subprocess
from pathlib import Path

HERE = Path(__file__).parent
SNRS = (10, 0)


def rms(path: Path) -> float:
    out = subprocess.run(["sox", str(path), "-n", "stat"], capture_output=True, text=True, check=True).stderr
    return float(re.search(r"RMS\s+amplitude:\s+([\d.]+)", out).group(1))


def main() -> None:
    items = [json.loads(x) for x in (HERE / "set.jsonl").read_text().splitlines() if x.strip()]
    for snr in SNRS:
        out_dir = HERE / f"clips-snr{snr}"
        out_dir.mkdir(exist_ok=True)
        lines = []
        for item in items:
            src = HERE / item["audio"]
            noise = out_dir / f".noise-{item['id']}.wav"
            secs = subprocess.run(["soxi", "-D", str(src)], capture_output=True, text=True, check=True).stdout
            subprocess.run(["sox", "-R", "-n", "-r", "16000", "-c", "1", "-b", "16", str(noise), "synth",
                            secs.strip(), "brownnoise", "vol", "0.5"], check=True)
            gain = 20 * math.log10(rms(src) / rms(noise)) - snr
            dst = out_dir / src.name
            # both halved, so the sum can't clip; the ratio between them is the SNR
            subprocess.run(["sox", "-R", "-m", "-v", "0.5", str(src), "-v", f"{0.5 * 10 ** (gain / 20):.6f}", str(noise),
                            "-b", "16", str(dst), "norm", "-1"], check=True)
            noise.unlink()
            lines.append(json.dumps({**item, "audio": f"clips-snr{snr}/{src.name}", "snr_db": snr,
                                     "noise": "brown"}))
        (HERE / f"set-snr{snr}.jsonl").write_text("\n".join(lines) + "\n")


if __name__ == "__main__":
    main()
