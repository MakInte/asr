"""Speech to text for mixed Kannada-English clips, using Whisper large-v3 on Apple silicon.

Settings found in the Phase 1 tests (testset/):
- Bring each clip to about -20 dBFS first; quiet recordings come out garbled otherwise.
- A short mixed-language prompt makes Whisper keep English words in English instead of
  spelling them in Kannada script.
- Mostly-English clips are transcribed as English.
- Whisper sometimes loops on one syllable; such output is retried with other settings.
"""

import os
import re
import zlib

import numpy as np

os.environ.setdefault("HF_HUB_OFFLINE", "1")  # the model is already downloaded; never go online

MODEL = "mlx-community/whisper-large-v3-mlx"
TARGET_DBFS = -20.0
# No numbers or amounts in here: Whisper sometimes copies prompt text into its output, and a
# copied amount would be indistinguishable from a real one.
PROMPT = "ಸರಿ, ನಾಳೆ meeting ಇದೆ. Okay, phone ಮಾಡ್ತೀನಿ, ಆಮೇಲೆ details ಹೇಳ್ತೀನಿ."
# Whisper's stock phrases for near-silence.
STOCK = {"thank you.", "thank you", "thanks for watching!", "thanks for watching.", "you", "bye.", "okay.", "um...", "so,"}
MIN_SECONDS = 0.8


def louder(a: np.ndarray, target_dbfs: float = TARGET_DBFS) -> np.ndarray:
    """Bring speech to the target level; peaks above 0.7 are rounded off instead of clipping."""
    rms = float(np.sqrt(np.mean(a ** 2))) or 1e-9
    b = a * min(10 ** (target_dbfs / 20) / rms, 40.0)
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


def copies_prompt(text: str) -> bool:
    """True if three or more prompt words appear in a row in the output."""
    words = PROMPT.replace(",", " ").replace(".", " ").split()
    flat = " ".join(text.replace(",", " ").replace(".", " ").split())
    return any(" ".join(words[i:i + 3]) in flat for i in range(len(words) - 2))


def stock_phrase(text: str, seconds: float) -> bool:
    return seconds < 2.5 and text.strip().lower() in STOCK


def transcribe(samples: np.ndarray) -> tuple[str, str]:
    """Returns (text, language) for one clip of 16 kHz mono float32 audio."""
    import mlx_whisper

    if len(samples) < MIN_SECONDS * 16000:
        return "", ""
    audio = louder(samples)
    first = mlx_whisper.transcribe(audio, path_or_hf_repo=MODEL, condition_on_previous_text=False,
                                   temperature=0.0, verbose=None)
    seconds = len(samples) / 16000
    if first.get("language") == "en" and not looping(first["text"]):
        text = first["text"].strip()
        return ("" if stock_phrase(text, seconds) else text), "en"
    best = None
    for temp in (0.0, 0.2, 0.4, 0.6):
        for prompt in (PROMPT, None):
            r = mlx_whisper.transcribe(audio, path_or_hf_repo=MODEL, language="kn", temperature=temp,
                                       initial_prompt=prompt, condition_on_previous_text=False,
                                       verbose=None)
            text = r["text"].strip()
            if not looping(text) and not (prompt and copies_prompt(text)):
                return ("" if stock_phrase(text, seconds) else text), "kn"
            best = best or text
    return "", "kn"  # only loops came out; treat as unintelligible
