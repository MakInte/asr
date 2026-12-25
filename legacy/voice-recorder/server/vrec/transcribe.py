"""Turns a day's recordings into transcribed conversations.

recordings/2026-11-21/*.wav  ->  conversations/2026-11-21/0710_conv-01/
    audio.wav          the conversation's recordings joined, at a steady level
    clips/             one clip per speaker turn (from vrec's splitter)
    transcript.json    per turn: speaker, start, end, clip, text, language
    transcript.md      the same, readable

Recordings belong to one conversation when each starts within `gap_minutes` of the
previous one ending (the board starts a new file every few minutes).
"""

import json
import re
import shutil
import wave
from dataclasses import replace
from datetime import datetime, timedelta, timezone
from pathlib import Path

import numpy as np

from . import asr, audio

IST = timezone(timedelta(hours=5, minutes=30), "IST")
NAME_TIME = re.compile(r"REC-(\d{8})-(\d{6})-IST", re.IGNORECASE)
JOIN_SILENCE_S = 1.0  # between joined recordings, so the splitter sees a pause


def recording_start(path: Path) -> datetime:
    m = NAME_TIME.search(path.name)
    if m:
        return datetime.strptime(m[1] + m[2], "%Y%m%d%H%M%S").replace(tzinfo=IST)
    return datetime.fromtimestamp(path.stat().st_mtime, IST)  # set from Drive's createdTime


def duration_s(path: Path) -> float:
    with wave.open(str(path)) as w:
        return w.getnframes() / w.getframerate()


def group(day_dir: Path, gap_minutes: float) -> list[list[Path]]:
    files = sorted((p for p in day_dir.glob("*.wav") if duration_s(p) >= 1.0), key=recording_start)
    groups: list[list[Path]] = []
    end = None
    for f in files:
        start = recording_start(f)
        if not groups or start - end > timedelta(minutes=gap_minutes):
            groups.append([])
        groups[-1].append(f)
        # Skipped silences make files shorter than the time they cover, so this end is early;
        # that only makes joining more generous.
        end = max(end or start, start + timedelta(seconds=duration_s(f)))
    return groups


def _fmt(seconds: float) -> str:
    m, s = divmod(int(seconds), 60)
    h, m = divmod(m, 60)
    return f"{h}:{m:02d}:{s:02d}" if h else f"{m:02d}:{s:02d}"


def transcribe_day(cfg, day: str, force: bool = False) -> None:
    day_dir = cfg.fetch_dest / day
    if not day_dir.is_dir():
        print(f"{day}: no recordings")
        return
    out_day = cfg.conversations_dir / day
    groups = group(day_dir, cfg.gap_minutes)
    pipeline = None
    for n, files in enumerate(groups, 1):
        start = recording_start(files[0])
        name = f"{start:%H%M}_conv-{n:02d}"
        folder = out_day / name
        sources = [f.name for f in files]
        done = folder / "transcript.json"
        if not force and done.exists() and json.loads(done.read_text()).get("sources") == sources:
            continue
        # A late upload can change how a day groups; drop any old folder for these recordings.
        for old in out_day.glob("*/transcript.json") if out_day.exists() else []:
            if set(json.loads(old.read_text()).get("sources", [])) & set(sources):
                shutil.rmtree(old.parent)

        if pipeline is None:
            from .pipeline import Pipeline
            pipeline = Pipeline(replace(cfg, output=cfg.conversations_dir, keep_original=True, rclone_remote=""))

        # 1. Join the recordings with a short pause between them, at a steady level.
        gap = np.zeros(int(JOIN_SILENCE_S * audio.SAMPLE_RATE), np.float32)
        parts = []
        for f in files:
            parts += [audio.load(f), gap]
        joined = asr.louder(np.concatenate(parts[:-1]))
        work = cfg.conversations_dir / ".work"
        work.mkdir(parents=True, exist_ok=True)
        tmp = work / f"{name}.wav"
        audio.save_wav(tmp, joined)

        # 2. Split at pauses and label speakers (into conversations/<day>/<name>/).
        print(f"{day} {name}: {len(files)} recording(s), {len(joined) / audio.SAMPLE_RATE / 60:.1f} min")
        made = pipeline.process(tmp, recorded_at=start)
        tmp.unlink()
        (made / "original.wav").rename(made / "audio.wav")
        assert made == folder, (made, folder)

        # 3. Transcribe each clip.
        manifest = json.loads((folder / "manifest.json").read_text())
        turns = []
        for c in manifest["clips"]:
            text, lang = asr.transcribe(audio.load(folder / c["file"]))
            turns.append({"speaker": c["speaker"], "start": c["start"], "end": c["end"],
                          "clip": c["file"], "text": text, "language": lang})
            if text:
                print(f"  [{_fmt(c['start'])}] {c['speaker']}: {text}", flush=True)

        clock = lambda s: (start + timedelta(seconds=s)).strftime("%H:%M")  # noqa: E731 - approximate
        lines = [f"# Conversation {day} {start:%H:%M} IST", "",
                 f"Recordings: {', '.join(sources)}  ",
                 f"Speakers: {', '.join(manifest['speakers']) or '-'}  ",
                 "Times are minutes into the conversation (pauses the recorder skipped aren't counted).", ""]
        for t in turns:
            if t["text"]:
                lines.append(f"**{t['speaker']}** [{_fmt(t['start'])}]: {t['text']}  ")
        (folder / "transcript.md").write_text("\n".join(lines) + "\n")
        done.write_text(json.dumps({
            "day": day, "start": start.isoformat(), "sources": sources, "model": asr.MODEL,
            "speakers": manifest["speakers"], "turns": turns,
        }, indent=1, ensure_ascii=False))
        print(f"  -> {folder}")


def transcribe(cfg, day: str | None = None, force: bool = False, include_today: bool = False) -> None:
    import fcntl
    cfg.conversations_dir.mkdir(parents=True, exist_ok=True)
    lock = open(cfg.conversations_dir / ".transcribe.lock", "w")
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        print("Another transcribe is already running.")
        return
    today = datetime.now(IST).strftime("%Y-%m-%d")
    if day:
        days = [day]
    else:
        days = sorted(p.name for p in cfg.fetch_dest.glob("20??-??-??") if p.is_dir())
        days = [d for d in days if include_today or d < today]
    for d in days:
        transcribe_day(cfg, d, force)
