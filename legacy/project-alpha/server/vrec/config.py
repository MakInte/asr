"""Loads config.toml, falling back to config.example.toml for anything missing."""

import tomllib
from dataclasses import dataclass
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


@dataclass
class Config:
    host: str
    port: int
    token: str
    inbox: Path
    output: Path
    pause_seconds: float
    max_clip_seconds: float
    min_clip_seconds: float
    padding_seconds: float
    vad_threshold: float
    num_speakers: int
    cluster_threshold: float
    match_threshold: float
    rclone_remote: str
    keep_original: bool
    fetch_dest: Path
    drive_folder: str
    drive_client_id: str
    drive_client_secret: str
    conversations_dir: Path
    gap_minutes: float
    llm_model: str
    llm_url: str
    timezone: str = ""  # empty: follow the device's Time zone setting
    models_dir: Path = ROOT / "models"
    speakers_file: Path = ROOT / "speakers.json"
    tls_dir: Path = ROOT / "tls"  # the receiver's HTTPS certificate and key (made on first run)


def _resolve(path: str) -> Path:
    p = Path(path).expanduser()
    return p if p.is_absolute() else (ROOT / p).resolve()


def load(path: Path | None = None) -> Config:
    data = tomllib.loads((ROOT / "config.example.toml").read_text())
    user_file = path or ROOT / "config.toml"
    if user_file.exists():
        for section, values in tomllib.loads(user_file.read_text()).items():
            data.setdefault(section, {}).update(values)

    s, p, sp, spk = data["server"], data["paths"], data["split"], data["speakers"]
    return Config(
        host=s["host"],
        port=int(s["port"]),
        token=s["token"],
        tls_dir=_resolve(s.get("tls_dir", "tls")),
        inbox=_resolve(p["inbox"]),
        output=_resolve(p["output"]),
        pause_seconds=float(sp["pause_seconds"]),
        max_clip_seconds=float(sp["max_clip_seconds"]),
        min_clip_seconds=float(sp["min_clip_seconds"]),
        padding_seconds=float(sp["padding_seconds"]),
        vad_threshold=float(sp["vad_threshold"]),
        num_speakers=int(spk["num_speakers"]),
        cluster_threshold=float(spk["cluster_threshold"]),
        match_threshold=float(spk["match_threshold"]),
        rclone_remote=data["sync"]["rclone_remote"],
        keep_original=bool(data["archive"]["keep_original"]),
        fetch_dest=_resolve(data["fetch"]["dest"]),
        drive_folder=data["fetch"]["drive_folder"],
        drive_client_id=data.get("drive", {}).get("client_id", ""),
        drive_client_secret=data.get("drive", {}).get("client_secret", ""),
        conversations_dir=_resolve(data["transcribe"]["dest"]),
        gap_minutes=float(data["transcribe"]["gap_minutes"]),
        llm_model=data["understand"]["model"],
        llm_url=data["understand"]["url"].rstrip("/"),
        timezone=data["fetch"].get("timezone", ""),
    )
