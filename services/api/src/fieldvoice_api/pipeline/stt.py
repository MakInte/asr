"""Speech to text on the appliance (plan 2.1, SRV-STT-1..3). Local models only: weights come from a path on
disk (`FV_STT_MODEL_DIR`), never a download, and nothing leaves the box.

* `SherpaEngine`: a sherpa-onnx transducer. On the appliance that is Parakeet TDT 0.6B v2 (an offline NeMo
  transducer, `mode="offline"`); tests use the small streaming Zipformer the phone ships (`mode="online"`).
  One loaded model serves every org: phrase boosting is per stream (sherpa-onnx's contextual biasing with
  `modified_beam_search`), from the org's circuits, hazard types, assets, materials and the corrections
  workers made (plan 2.4).
* `decode_flac(chunks)`: the session's FLAC chunks, in order, as one 16 kHz mono float32 signal.

Long audio is cut into windows of at most `WINDOW_S` at the quietest point near each limit, so memory stays
flat and each window becomes one transcript segment.
"""

from __future__ import annotations

import io
import math
import re
import threading
from dataclasses import dataclass, field
from pathlib import Path
from typing import Protocol

import numpy as np

SAMPLE_RATE = 16000
WINDOW_S = 25.0            # Parakeet takes far more; shorter windows keep latency and memory even
TAIL_PAD_S = 1.0           # a streaming model needs trailing silence to flush its last words
LEAD_PAD_S = 1.0           # and leading silence, or it drops the first words (measured: evals/stt/README.md)
#: Parakeet (offline) answered nothing at all for a clip whose speech starts on its first sample, and the
#: whole clip once given half a second of silence first (T7.4, evals/stt clip 06). A recording that starts
#: as the button is pressed does that.
OFFLINE_LEAD_PAD_S = 0.5
MAX_HOTWORDS = 400


class AudioError(Exception):
    pass


@dataclass
class Word:
    w: str
    t_ms: int
    end_ms: int | None = None
    #: How sure the model was of the word's least sure piece (0–1), when the engine says (Rscribe T7.5: the
    #: phone underlines the words below its threshold so the scouter checks those first).
    conf: float | None = None

    def as_dict(self) -> dict:
        return ({"w": self.w, "t_ms": self.t_ms} | ({"end_ms": self.end_ms} if self.end_ms is not None else {})
                | ({"conf": self.conf} if self.conf is not None else {}))


@dataclass
class Segment:
    idx: int
    start_ms: int
    end_ms: int
    text: str
    words: list[Word] = field(default_factory=list)

    def as_dict(self) -> dict:
        out = {"idx": self.idx, "start_ms": self.start_ms, "end_ms": self.end_ms, "text": self.text}
        return out | ({"words": [w.as_dict() for w in self.words]} if self.words else {})


@dataclass
class Transcript:
    engine: str
    segments: list[Segment]
    audio_ms: int

    @property
    def text(self) -> str:
        return " ".join(s.text for s in self.segments if s.text).strip()

    def as_dict(self, id: str) -> dict:
        """The review bundle's `transcript` (schemas/review-bundle.schema.json $defs/transcript)."""
        return {"id": id, "kind": "final", "engine": self.engine, "segments": [s.as_dict() for s in self.segments]}


class SpeechEngine(Protocol):
    name: str

    def transcribe(self, pcm: np.ndarray, hotwords: list[str]) -> Transcript: ...


# ---- audio -------------------------------------------------------------------------------------


def decode_flac(chunks: list[bytes]) -> np.ndarray:
    """The chunks (each a whole FLAC stream, 16 kHz mono, as the manifest requires) joined in order."""
    import soundfile as sf

    parts = []
    for i, data in enumerate(chunks, start=1):
        try:
            pcm, sr = sf.read(io.BytesIO(data), dtype="float32", always_2d=True)
        except (RuntimeError, sf.LibsndfileError) as e:
            raise AudioError(f"chunk {i} is not readable FLAC: {e}") from e
        if sr != SAMPLE_RATE:
            raise AudioError(f"chunk {i} is {sr} Hz; the manifest requires {SAMPLE_RATE}")
        parts.append(pcm[:, 0])
    return np.concatenate(parts) if parts else np.zeros(0, np.float32)


def windows(pcm: np.ndarray, max_s: float = WINDOW_S) -> list[tuple[int, int]]:
    """[start, end) sample ranges of at most `max_s`, cut at the quietest 20 ms in the last 5 s of each."""
    n, size = len(pcm), int(max_s * SAMPLE_RATE)
    out, start = [], 0
    frame = SAMPLE_RATE // 50
    while n - start > size:
        lo, hi = start + size - 5 * SAMPLE_RATE, start + size
        frames = pcm[lo:hi][: (hi - lo) // frame * frame].reshape(-1, frame)
        cut = lo + int(np.argmin((frames ** 2).mean(axis=1))) * frame + frame // 2
        out.append((start, cut))
        start = cut
    if n - start > 0:
        out.append((start, n))
    return out


# ---- phrase boosting ---------------------------------------------------------------------------


class Tokenizer:
    """Phrases → the model's BPE tokens ("▁PO LE"), greedy longest match over tokens.txt. sherpa-onnx wants
    hotwords already tokenized unless it has the SentencePiece model, which the exports don't ship."""

    def __init__(self, tokens_path: Path) -> None:
        self.vocab = {line.rsplit(" ", 1)[0] for line in tokens_path.read_text(encoding="utf-8").splitlines() if line}
        letters = "".join(t for t in self.vocab if len(t) == 1)
        self.upper = sum(c.isupper() for c in letters) >= sum(c.islower() for c in letters)

    def encode(self, phrase: str) -> list[str] | None:
        out = []
        for word in re.findall(r"[A-Za-z0-9']+", phrase):
            s = "▁" + (word.upper() if self.upper else word.lower())
            i = 0
            while i < len(s):
                for j in range(len(s), i, -1):
                    if s[i:j] in self.vocab:
                        out.append(s[i:j])
                        i = j
                        break
                else:
                    return None
        return out or None


def hotword_string(tok: Tokenizer, phrases: list[str], limit: int = MAX_HOTWORDS) -> str:
    """sherpa-onnx's per-stream form: tokens joined by spaces, phrases by '/'. Duplicates and phrases the
    vocabulary can't spell are dropped."""
    seen, out = set(), []
    for p in phrases:
        toks = tok.encode(p)
        if toks and (key := " ".join(toks)) not in seen:
            seen.add(key)
            out.append(key)
        if len(out) >= limit:
            break
    return "/".join(out)


# ---- the engine --------------------------------------------------------------------------------


def _one(d: Path, pattern: str) -> str:
    found = sorted(d.glob(pattern))
    int8 = [f for f in found if ".int8." in f.name]
    if not found:
        raise FileNotFoundError(f"no {pattern} in {d}")
    return str((int8 or found)[0])


class SherpaEngine:
    """A sherpa-onnx transducer from a local directory (encoder*, decoder*, joiner*.onnx and tokens.txt)."""

    def __init__(self, model_dir: str, *, mode: str = "offline", threads: int = 4, provider: str = "cpu",
                 hotwords_score: float = 2.0) -> None:
        import sherpa_onnx

        d = Path(model_dir)
        if not d.is_dir():
            raise FileNotFoundError(f"speech model directory {d} doesn't exist")
        files = dict(encoder=_one(d, "encoder*.onnx"), decoder=_one(d, "decoder*.onnx"),
                     joiner=_one(d, "joiner*.onnx"), tokens=str(d / "tokens.txt"))
        common = dict(num_threads=threads, decoding_method="modified_beam_search", hotwords_score=hotwords_score,
                      provider=provider)
        if mode == "online":
            self.recognizer = sherpa_onnx.OnlineRecognizer.from_transducer(**files, **common)
        elif mode == "offline":
            self.recognizer = sherpa_onnx.OfflineRecognizer.from_transducer(
                **files, **common, model_type="nemo_transducer" if "nemo" in d.name or "parakeet" in d.name else "")
        else:
            raise ValueError(f"unknown speech model mode {mode!r}")
        self.mode = mode
        self.name = f"sherpa-onnx:{d.name}"
        self.tokenizer = Tokenizer(d / "tokens.txt")
        self._lock = threading.Lock()   # one decode at a time per loaded model: the GPU is the limit anyway

    def transcribe(self, pcm: np.ndarray, hotwords: list[str]) -> Transcript:
        hw = hotword_string(self.tokenizer, hotwords)
        segments = []
        for start, end in windows(pcm):
            text, tokens, times, logp = self._decode(pcm[start:end], hw)
            off, end_ms = start * 1000 // SAMPLE_RATE, end * 1000 // SAMPLE_RATE
            words = _words(tokens, times, off, logp)
            for w in words:   # a streaming model emits late; the padding after the audio isn't speech
                w.t_ms = min(w.t_ms, end_ms)
                w.end_ms = min(w.end_ms, end_ms) if w.end_ms is not None else end_ms
            segments.append(Segment(len(segments), off, end_ms, _clean(text), words))
        return Transcript(self.name, segments, len(pcm) * 1000 // SAMPLE_RATE)

    def _decode(self, pcm: np.ndarray, hw: str):
        with self._lock:
            r = self.recognizer
            s = r.create_stream(hw) if hw else r.create_stream()
            if self.mode == "online":
                s.accept_waveform(SAMPLE_RATE, np.zeros(int(LEAD_PAD_S * SAMPLE_RATE), np.float32))
                s.accept_waveform(SAMPLE_RATE, pcm)
                s.accept_waveform(SAMPLE_RATE, np.zeros(int(TAIL_PAD_S * SAMPLE_RATE), np.float32))
                s.input_finished()
                while r.is_ready(s):
                    r.decode_stream(s)
                res = r.get_result_all(s)
                return (res.text, list(res.tokens), [max(0.0, t - LEAD_PAD_S) for t in res.timestamps],
                        list(getattr(res, "ys_probs", None) or []))
            s.accept_waveform(SAMPLE_RATE, np.concatenate([np.zeros(int(OFFLINE_LEAD_PAD_S * SAMPLE_RATE), np.float32),
                                                           pcm.astype(np.float32, copy=False)]))
            r.decode_stream(s)
            res = s.result
            return (res.text, list(res.tokens), [max(0.0, t - OFFLINE_LEAD_PAD_S) for t in res.timestamps],
                    list(getattr(res, "ys_log_probs", None) or []))


def _clean(text: str) -> str:
    text = " ".join(text.split())
    # The small English Zipformers answer in capitals; reviewers read lower case more easily.
    return text.lower() if text.isupper() else text


def _words(tokens: list[str], times: list[float], offset_ms: int, logp: list[float] | None = None) -> list[Word]:
    """Tokens that start with a space or '▁' begin a word; a word's time is its first token's. With the
    tokens' log probabilities (sherpa-onnx `ys_probs` online, `ys_log_probs` offline, both natural logs), a
    word's confidence is its least likely token's probability: one shaky piece makes the word worth a look."""
    words: list[Word] = []
    lows: list[float] = []
    have = bool(logp) and len(logp) == len(tokens)
    pending = True   # a bare space token starts the next word
    for i, (tok, t) in enumerate(zip(tokens, times)):
        starts = pending or tok.startswith((" ", "▁"))
        piece = tok.replace("▁", " ").strip()
        pending = not piece
        if not piece:
            continue
        if starts:
            if words:
                words[-1].end_ms = offset_ms + int(t * 1000)
            words.append(Word(piece, offset_ms + int(t * 1000)))
            lows.append(0.0)
        else:
            words[-1].w += piece
        if have:
            lows[-1] = min(lows[-1], logp[i])
    for w, low in zip(words, lows):
        if w.w.isupper():
            w.w = w.w.lower()
        if have:
            w.conf = round(math.exp(low), 3)
    return words


class ScriptedEngine:
    """For tests and drills: answers a fixed text whatever the audio (plan 6 storm drill)."""

    def __init__(self, text: str, name: str = "scripted") -> None:
        self.text, self.name = text, name
        self.calls: list[list[str]] = []

    def transcribe(self, pcm: np.ndarray, hotwords: list[str]) -> Transcript:
        self.calls.append(list(hotwords))
        ms = len(pcm) * 1000 // SAMPLE_RATE
        return Transcript(self.name, [Segment(0, 0, ms, self.text)], ms)
