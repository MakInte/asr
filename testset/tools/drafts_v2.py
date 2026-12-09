"""Second Whisper draft: louder audio, a mixed Kannada-English prompt, and retries for
repetition loops. Writes testset/drafts-v2.txt with the old and new draft side by side."""
import re
import sys
import zlib
from pathlib import Path

import mlx_whisper
import numpy as np

T = Path(__file__).resolve().parent.parent
MODEL = "mlx-community/whisper-large-v3-mlx"
SR = 16000
TARGET_DBFS = -20.0
# Shows Whisper that English words stay in English inside Kannada sentences.
PROMPT = "ಸರಿ, ನಾಳೆ meeting ಇದೆ. Okay, phone ಮಾಡ್ತೀನಿ, ಆಮೇಲೆ details ಹೇಳ್ತೀನಿ."  # no numbers: Whisper can copy them


def load(path: Path) -> np.ndarray:
    import wave
    with wave.open(str(path)) as w:
        a = np.frombuffer(w.readframes(w.getnframes()), np.int16).astype(np.float32) / 32768
    return a


def louder(a: np.ndarray) -> np.ndarray:
    """Bring speech to about -20 dBFS; peaks above 0.7 are rounded off instead of clipping."""
    rms = float(np.sqrt(np.mean(a ** 2))) or 1e-9
    gain = min(10 ** (TARGET_DBFS / 20) / rms, 40.0)
    b = a * gain
    knee = 0.7
    over = np.abs(b) > knee
    b[over] = np.sign(b[over]) * (knee + (1 - knee) * np.tanh((np.abs(b[over]) - knee) / (1 - knee)))
    return b.astype(np.float32)


def looping(text: str) -> bool:
    if len(text) < 20:
        return False
    if len(text.encode()) / len(zlib.compress(text.encode())) > 2.4:
        return True
    return bool(re.search(r"(.{2,12}?)\1{4,}", text))


def transcribe(audio: np.ndarray) -> tuple[str, str]:
    # Mostly-English clips come out better as English than as Kannada transliteration.
    first = mlx_whisper.transcribe(audio, path_or_hf_repo=MODEL, condition_on_previous_text=False,
                                   temperature=0.0)
    if first.get("language") == "en" and not looping(first["text"]):
        return first["text"].strip(), "en"
    best = None
    for temp in (0.0, 0.2, 0.4, 0.6):
        for prompt in (PROMPT, None):
            r = mlx_whisper.transcribe(audio, path_or_hf_repo=MODEL, language="kn", temperature=temp,
                                       initial_prompt=prompt, condition_on_previous_text=False)
            text = r["text"].strip()
            if not looping(text) and PROMPT not in text:
                return text, f"kn t={temp}{' prompt' if prompt else ''}"
            best = best or text
    return best, "kn (still looping)"


def old_drafts() -> dict[str, str]:
    drafts, name = {}, None
    for line in (T / "references.txt").read_text().splitlines():
        if line.startswith("### "):
            name = line[4:].split()[0]
        elif name and line and not line.startswith("#"):
            drafts[name] = line
            name = None
    return drafts


def main() -> None:
    old = old_drafts()
    out = ["# Draft 1 = Whisper as before. Draft 2 = louder audio, mixed-language prompt, loop retries.", ""]
    for clip in sorted((T / "clips").glob("*.wav")):
        a = load(clip)
        before = 20 * np.log10(np.sqrt(np.mean(a ** 2)) + 1e-9)
        text, how = transcribe(louder(a))
        print(f"{clip.name[:24]}  [{how}]  {text[:70]}", flush=True)
        out += [f"### {clip.name}   (was {before:.0f} dBFS)",
                f"1: {old.get(clip.name, '')}",
                f"2: {text}   [{how}]", ""]
    (T / "drafts-v2.txt").write_text("\n".join(out))
    print(f"\nWrote {T / 'drafts-v2.txt'}")


if __name__ == "__main__":
    sys.exit(main())
