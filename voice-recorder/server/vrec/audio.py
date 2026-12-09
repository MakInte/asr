"""Reading any audio format through ffmpeg, and writing 16 kHz mono WAV clips."""

import subprocess
import wave
from pathlib import Path

import numpy as np

SAMPLE_RATE = 16000


def load(path: Path) -> np.ndarray:
    """Decode any audio file to 16 kHz mono float32. Stereo is averaged into one channel."""
    result = subprocess.run(
        ["ffmpeg", "-nostdin", "-v", "error", "-i", str(path),
         "-ac", "1", "-ar", str(SAMPLE_RATE), "-f", "f32le", "-"],
        capture_output=True,
    )
    if result.returncode != 0:
        raise RuntimeError(f"ffmpeg could not read {path.name}: {result.stderr.decode().strip()}")
    return np.frombuffer(result.stdout, dtype=np.float32).copy()


def save_wav(path: Path, samples: np.ndarray) -> None:
    pcm = (np.clip(samples, -1.0, 1.0) * 32767).astype("<i2")
    with wave.open(str(path), "wb") as out:
        out.setnchannels(1)
        out.setsampwidth(2)
        out.setframerate(SAMPLE_RATE)
        out.writeframes(pcm.tobytes())
