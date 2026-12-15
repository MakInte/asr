"""Turns one recording into speaker-labelled clips split at pauses.

1. Decode to 16 kHz mono.
2. Diarization: work out who spoke when (speaker turns).
3. Identify each voice against speakers.json so names stay consistent across recordings.
4. Voice activity detection: find speech separated by pauses.
5. Cut each speech region at speaker changes and at max_clip_seconds, then save the clips
   and a manifest (CSV and JSON) to the output folder.
"""

import csv
import json
import shutil
import subprocess
import threading
from dataclasses import asdict, dataclass
from datetime import datetime
from pathlib import Path

import numpy as np
import sherpa_onnx

from . import audio, models
from .config import Config
from .speakers import SpeakerRegistry

SR = audio.SAMPLE_RATE
# Up to this much of each person's speech is used to recognize their voice.
_MAX_ID_SECONDS = 45.0
# Voices heard for less than this are too short to recognize reliably; they are labelled
# "Unknown" and not remembered.
_MIN_ID_SECONDS = 2.0


@dataclass
class Turn:
    start: float
    end: float
    label: int


@dataclass
class Clip:
    file: str
    speaker: str
    start: float
    end: float
    duration: float


class Pipeline:
    def __init__(self, cfg: Config):
        self.cfg = cfg
        paths = models.ensure(cfg.models_dir)
        self._vad_model = str(paths[models.VAD])
        self._embedding_config = sherpa_onnx.SpeakerEmbeddingExtractorConfig(
            model=str(paths[models.EMBEDDING]), num_threads=2)
        self._embedder = sherpa_onnx.SpeakerEmbeddingExtractor(self._embedding_config)
        self._diarizer = sherpa_onnx.OfflineSpeakerDiarization(
            sherpa_onnx.OfflineSpeakerDiarizationConfig(
                segmentation=sherpa_onnx.OfflineSpeakerSegmentationModelConfig(
                    pyannote=sherpa_onnx.OfflineSpeakerSegmentationPyannoteModelConfig(
                        model=str(paths[models.SEGMENTATION])),
                    num_threads=2),
                embedding=self._embedding_config,
                clustering=sherpa_onnx.FastClusteringConfig(
                    num_clusters=cfg.num_speakers if cfg.num_speakers > 0 else -1,
                    threshold=cfg.cluster_threshold),
                min_duration_on=0.3,
                min_duration_off=0.5,
            ))
        self.speakers = SpeakerRegistry(cfg.speakers_file)
        # The models are shared, so recordings are processed one at a time.
        self._lock = threading.Lock()

    # ---- steps -------------------------------------------------------------------------

    def embed(self, samples: np.ndarray) -> np.ndarray:
        stream = self._embedder.create_stream()
        stream.accept_waveform(SR, samples)
        stream.input_finished()
        return np.asarray(self._embedder.compute(stream), dtype=np.float32)

    def _diarize(self, samples: np.ndarray) -> list[Turn]:
        result = self._diarizer.process(samples).sort_by_start_time()
        return [Turn(t.start, t.end, t.speaker) for t in result]

    def _name_speakers(self, samples: np.ndarray, turns: list[Turn], labels: set[int]) -> dict[int, str]:
        """Name the voices in `labels` (the ones that own at least one clip)."""
        names: dict[int, str] = {-1: "Unknown"}
        # Longest talkers first, so the clearest voices claim their names first.
        talk_time: dict[int, float] = {}
        for t in turns:
            if t.label in labels:
                talk_time[t.label] = talk_time.get(t.label, 0.0) + t.end - t.start
        for label in sorted(talk_time, key=talk_time.get, reverse=True):
            if talk_time[label] < _MIN_ID_SECONDS:
                names[label] = "Unknown"
                continue
            pieces, total = [], 0.0
            for t in sorted((t for t in turns if t.label == label), key=lambda t: t.start - t.end):
                pieces.append(samples[int(t.start * SR):int(t.end * SR)])
                total += t.end - t.start
                if total >= _MAX_ID_SECONDS:
                    break
            name, _ = self.speakers.identify(
                self.embed(np.concatenate(pieces)), self.cfg.match_threshold, set(names.values()) - {"Unknown"})
            names[label] = name
        return names

    def _speech_regions(self, samples: np.ndarray) -> list[tuple[float, float]]:
        config = sherpa_onnx.VadModelConfig(
            silero_vad=sherpa_onnx.SileroVadModelConfig(
                model=self._vad_model,
                threshold=self.cfg.vad_threshold,
                min_silence_duration=self.cfg.pause_seconds,
                min_speech_duration=0.25,
                max_speech_duration=self.cfg.max_clip_seconds,
            ),
            sample_rate=SR,
        )
        vad = sherpa_onnx.VoiceActivityDetector(config, buffer_size_in_seconds=max(60, len(samples) / SR + 5))
        window = config.silero_vad.window_size
        regions = []
        for i in range(0, len(samples), window):
            vad.accept_waveform(samples[i:i + window])
            while not vad.empty():
                regions.append((vad.front.start / SR, (vad.front.start + len(vad.front.samples)) / SR))
                vad.pop()
        vad.flush()
        while not vad.empty():
            regions.append((vad.front.start / SR, (vad.front.start + len(vad.front.samples)) / SR))
            vad.pop()
        return regions

    def _cut(self, regions, turns: list[Turn]) -> list[tuple[float, float, int]]:
        """Split speech regions where the speaker changes; label each piece (-1 = unknown)."""
        pieces = []
        for start, end in regions:
            overlapping = [t for t in turns if t.end > start and t.start < end]
            if not overlapping:
                pieces.append((start, end, -1))
                continue
            # Boundaries where the speaker changes inside this region.
            cuts = [start]
            for prev, nxt in zip(overlapping, overlapping[1:]):
                if nxt.label != prev.label:
                    boundary = (prev.end + nxt.start) / 2 if nxt.start > prev.end else nxt.start
                    if cuts[-1] < boundary < end:
                        cuts.append(boundary)
            cuts.append(end)
            for a, b in zip(cuts, cuts[1:]):
                # Label by whoever talks most within the piece.
                share: dict[int, float] = {}
                for t in overlapping:
                    share[t.label] = share.get(t.label, 0.0) + max(0.0, min(b, t.end) - max(a, t.start))
                label = max(share, key=share.get)
                pieces.append((a, b, label if share[label] > 0 else -1))
        # Merge tiny fragments into the previous piece of the same region.
        merged: list[tuple[float, float, int]] = []
        for a, b, who in pieces:
            if merged and b - a < self.cfg.min_clip_seconds and abs(merged[-1][1] - a) < 1e-3:
                merged[-1] = (merged[-1][0], b, merged[-1][2])
            else:
                merged.append((a, b, who))
        # Voice detection only loosely respects the length limit; cut anything still too long
        # into equal parts.
        limited = []
        for a, b, who in merged:
            parts = max(1, int(np.ceil((b - a) / self.cfg.max_clip_seconds)))
            step = (b - a) / parts
            limited.extend((a + i * step, a + (i + 1) * step, who) for i in range(parts))
        return [p for p in limited if p[1] - p[0] >= self.cfg.min_clip_seconds]

    # ---- whole recording ---------------------------------------------------------------

    def process(self, source: Path, recorded_at: datetime | None = None, device: str = "") -> Path:
        with self._lock:
            return self._process(source, recorded_at, device)

    def _process(self, source: Path, recorded_at: datetime | None, device: str) -> Path:
        samples = audio.load(source)
        duration = len(samples) / SR
        when = recorded_at or datetime.fromtimestamp(source.stat().st_mtime)

        turns = self._diarize(samples) if duration >= 1.0 else []
        labelled = self._cut(self._speech_regions(samples), turns)
        names = self._name_speakers(samples, turns, {label for _, _, label in labelled})
        pieces = [(a, b, names[label]) for a, b, label in labelled]

        folder = self.cfg.output / when.strftime("%Y-%m-%d") / source.stem
        day = (self.cfg.output / when.strftime("%Y-%m-%d")).resolve()
        if folder.resolve().parent != day:
            raise ValueError(f"unsafe recording name: {source.name!r}")
        clips_dir = folder / "clips"
        if folder.exists():
            shutil.rmtree(folder)
        clips_dir.mkdir(parents=True)

        pad = self.cfg.padding_seconds
        clips: list[Clip] = []
        for i, (a, b, who) in enumerate(pieces, 1):
            a0, b0 = max(0.0, a - pad), min(duration, b + pad)
            name = f"{i:04d}_{who}_{_stamp(a)}.wav"
            audio.save_wav(clips_dir / name, samples[int(a0 * SR):int(b0 * SR)])
            clips.append(Clip(f"clips/{name}", who, round(a, 2), round(b, 2), round(b - a, 2)))

        if self.cfg.keep_original:
            shutil.copy2(source, folder / f"original{source.suffix.lower()}")

        summary = {
            "source": source.name,
            "device": device,
            "recorded_at": when.isoformat(timespec="seconds"),
            "duration_seconds": round(duration, 2),
            "speakers": sorted({c.speaker for c in clips}),
            "clips": [asdict(c) for c in clips],
        }
        (folder / "manifest.json").write_text(json.dumps(summary, indent=2, ensure_ascii=False))
        with open(folder / "manifest.csv", "w", newline="") as f:
            writer = csv.writer(f)
            writer.writerow(["file", "speaker", "start", "end", "duration"])
            for c in clips:
                writer.writerow([c.file, c.speaker, c.start, c.end, c.duration])

        if self.cfg.rclone_remote:
            remote = f"{self.cfg.rclone_remote.rstrip('/')}/{when:%Y-%m-%d}/{source.stem}"
            subprocess.run(["rclone", "copy", str(folder), remote], check=True)

        talk = {n: round(sum(c.duration for c in clips if c.speaker == n), 1) for n in summary["speakers"]}
        print(f"{source.name}: {len(clips)} clips, {duration:.0f}s, speakers {talk or 'none'} -> {folder}")
        return folder


def _stamp(seconds: float) -> str:
    m, s = divmod(int(seconds), 60)
    h, m = divmod(m, 60)
    return f"{h:02d}h{m:02d}m{s:02d}s" if h else f"{m:02d}m{s:02d}s"
