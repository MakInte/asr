"""Session package models: events.jsonl, trail.jsonl and manifest.json.

Mirrors /schemas/session-event, trail-point and session-manifest. Hand-written rather than
generated: the event schema is a flat envelope with `if/then` bodies and an open set of types,
which code generators don't model. Conformance tests in tests/ keep this file honest.

Every model keeps unknown properties (``extra="allow"``), so a read-then-write is lossless.
"""

from __future__ import annotations

from typing import Annotated, Any, Literal

from pydantic import BaseModel, ConfigDict, Field, model_serializer

ULID = Annotated[str, Field(pattern=r"^[0-9A-HJKMNP-TV-Z]{26}$")]
SHA256 = Annotated[str, Field(pattern=r"^[0-9a-f]{64}$")]
Frame = Annotated[int, Field(ge=0)]
Epoch = Annotated[int, Field(ge=0)]
Deg360 = Annotated[float, Field(ge=0, lt=360)]

Trigger = Literal["app_button", "notification", "widget", "tile", "media_button", "wake_word", "voice_command", "system"]
EndReason = Literal[
    "end_phrase", "silence_timeout", "max_duration", "button", "cancelled", "phone_call", "mic_lost",
    "storage", "battery", "thermal", "pause", "shift_stop", "process_death",
]
LocationProvider = Literal["fused", "gps", "network", "unknown"]


class _Open(BaseModel):
    model_config = ConfigDict(extra="allow", frozen=True)


# ---- events --------------------------------------------------------------------------------


class Event(_Open):
    """Envelope. Subclasses add the body fields of one known type."""

    v: Literal[1] = 1
    seq: Annotated[int, Field(ge=0)]
    t_mono_ns: Annotated[int, Field(ge=0)]
    boot: Annotated[int, Field(ge=0)]
    t_utc_ms: int | None = None
    type: Annotated[str, Field(pattern=r"^([a-z][a-z0-9_]*|ext\.[a-z0-9_]+\.[a-z0-9_]+)$")]


class PhraseSpan(_Open):
    keyword_id: str
    epoch: Epoch
    start_frame: Frame
    end_frame: Frame
    score: float | None = None


class SessionStart(Event):
    type: Literal["session_start"]
    session_id: ULID
    shift_id: ULID
    trigger: Trigger
    epoch: Epoch
    start_frame: Frame
    pre_roll_ms: Annotated[int, Field(ge=0, le=2000)]
    purpose: Literal["report", "slot_answer"] | None = None


class ClockAnchor(Event):
    type: Literal["clock_anchor"]
    utc_ms: int
    tz: str
    reason: Literal["periodic", "state", "clock_change", "session_open", "session_close"]
    gnss_utc_ms: int | None = None
    gnss_fix_mono_ns: int | None = None


class AudioEpoch(Event):
    type: Literal["audio_epoch"]
    epoch: Epoch
    sample_rate: Literal[16000]
    source: Literal["voice_recognition", "unprocessed", "mic"]
    device_type: Literal["builtin", "wired", "usb", "bt_sco", "ble_headset", "unknown"]
    reason: Literal["shift_start", "resume", "route", "read_error", "manual"]
    device_name: str | None = None


class AudioAnchor(Event):
    type: Literal["audio_anchor"]
    epoch: Epoch
    frame_pos: Frame
    read_frames: Frame
    timebase: Literal["boottime"]


class Wake(Event):
    type: Literal["wake"]
    engine: str
    model_id: str
    keyword_id: str
    epoch: Epoch
    start_frame: Frame
    end_frame: Frame
    phrase: str | None = None
    score: float | None = None
    ignored: Literal["refractory", "blocked"] | None = None


class Button(Event):
    type: Literal["button"]
    source: Literal["app", "notification", "widget", "tile", "media_button", "headset_hook"]
    action: Literal["record", "stop", "discard", "pause", "resume", "urgent", "undo_discard"]
    keycode: int | None = None


class EndCandidate(Event):
    type: Literal["end_candidate"]
    keyword_id: str
    epoch: Epoch
    start_frame: Frame
    end_frame: Frame
    score: float | None = None


class EndRejected(Event):
    type: Literal["end_rejected"]
    keyword_id: str
    epoch: Epoch
    start_frame: Frame
    end_frame: Frame
    score: float | None = None


class End(Event):
    type: Literal["end"]
    reason: EndReason
    epoch: Epoch
    end_frame: Frame
    phrase: PhraseSpan | None = None
    trailing_silence_ms: Annotated[int, Field(ge=0)] | None = None


class Continue(Event):
    type: Literal["continue"]
    epoch: Epoch
    resume_frame: Frame
    gap_ms: Annotated[int, Field(ge=0)]
    keyword_id: str | None = None


class Cancel(Event):
    type: Literal["cancel"]
    via: Literal["phrase", "button", "notification"]
    keyword_id: str | None = None


class Vad(Event):
    type: Literal["vad"]
    speech: bool
    epoch: Epoch
    frame: Frame
    prev_dur_ms: Annotated[int, Field(ge=0)] | None = None


class Command(Event):
    type: Literal["command"]
    role: Literal["confirm", "change", "cancel", "repeat", "later", "details", "continue", "pause"]
    keyword_id: str
    context: Literal["review", "recording", "closing", "idle"]
    score: float | None = None
    slot: str | None = None
    report_id: str | None = None


class UrgentHint(Event):
    type: Literal["urgent_hint"]
    via: Literal["keyword", "button", "report_type"]
    keyword_id: str | None = None


class VoiceCommand(Event):
    """Rscribe T8.5: a voice command the phone heard; an asset's is the phone's hint of what the report is about."""
    type: Literal["voice_command"]
    command: Literal["mark_in_progress", "mark_fixed", "etr", "take_photo", "road_blocked", "flooding", "asset"]
    context: Literal["review", "recording", "closing", "idle"]
    keyword_id: str | None = None
    value: Annotated[str, Field(max_length=40)] | None = None


class _LocationFields(_Open):
    lat: Annotated[float, Field(ge=-90, le=90)]
    lon: Annotated[float, Field(ge=-180, le=180)]
    provider: LocationProvider
    acc_m: Annotated[float, Field(ge=0)] | None = None
    alt_m: float | None = None
    v_acc_m: Annotated[float, Field(ge=0)] | None = None
    speed_mps: Annotated[float, Field(ge=0)] | None = None
    speed_acc_mps: Annotated[float, Field(ge=0)] | None = None
    bearing_deg: Deg360 | None = None
    bearing_acc_deg: Annotated[float, Field(ge=0)] | None = None
    fix_utc_ms: int | None = None
    cum_dist_m: Annotated[float, Field(ge=0)] | None = None
    approximate: bool | None = None
    mock: bool | None = None
    mode: Literal["idle", "recording"] | None = None


class Location(Event, _LocationFields):
    type: Literal["location"]


class Heading(Event):
    type: Literal["heading"]
    azimuth_mag_deg: Deg360
    source: Literal["rotation_vector", "geomagnetic_rotation_vector"]
    accuracy: Annotated[int, Field(ge=0, le=3)]
    declination_deg: float | None = None
    azimuth_true_deg: Deg360 | None = None
    pitch_deg: float | None = None
    roll_deg: float | None = None


class Activity(Event):
    type: Literal["activity"]
    activity: Literal["in_vehicle", "on_bicycle", "running", "still", "walking"]
    transition: Literal["enter", "exit"]
    source: Literal["transition_api", "speed_fallback"] | None = None


class RouteChange(Event):
    type: Literal["route_change"]
    from_: Annotated[str, Field(alias="from")]
    to: str
    reason: Literal["device_added", "device_removed", "routing_callback", "requested", "route_failed", "repinned_builtin"]
    latency_ms: Annotated[int, Field(ge=0)] | None = None


class Gap(Event):
    type: Literal["gap"]
    epoch: Epoch
    start_frame: Frame
    cause: Literal["overrun", "silenced", "zero", "read_error", "route", "process_death"]
    end_frame: Frame | None = None


class MicState(Event):
    type: Literal["mic_state"]
    silenced: bool
    cause: Literal["client_silenced", "zero_run", "call", "permission"]


class State(Event):
    type: Literal["state"]
    from_: Annotated[str, Field(alias="from")]
    to: str
    event: str | None = None
    reason: str | None = None


class Chunk(Event):
    type: Literal["chunk"]
    chunk_seq: Annotated[int, Field(ge=1)]
    epoch: Epoch
    start_frame: Frame
    frames: Annotated[int, Field(ge=0)]
    sha256: SHA256 | None = None


class Battery(Event):
    type: Literal["battery"]
    pct: Annotated[int, Field(ge=0, le=100)]
    charging: bool
    power_save: bool | None = None
    temp_c: float | None = None


class Network(Event):
    type: Literal["network"]
    online: bool
    transport: Literal["wifi", "cellular", "ethernet", "vpn", "none"] | None = None
    metered: bool | None = None
    airplane: bool | None = None


class Thermal(Event):
    type: Literal["thermal"]
    status: Literal["none", "light", "moderate", "severe", "critical", "emergency", "shutdown"]


class ClockChange(Event):
    type: Literal["clock_change"]
    kind: Literal["time_set", "timezone"]
    old_tz: str | None = None
    new_tz: str | None = None


class Error(Event):
    type: Literal["error"]
    code: str
    detail: Annotated[str, Field(max_length=500)] | None = None


EVENT_TYPES: dict[str, type[Event]] = {
    cls.model_fields["type"].annotation.__args__[0]: cls  # type: ignore[union-attr]
    for cls in (
        SessionStart, ClockAnchor, AudioEpoch, AudioAnchor, Wake, Button, EndCandidate, EndRejected, End,
        Continue, Cancel, Vad, Command, UrgentHint, VoiceCommand, Location, Heading, Activity, RouteChange, Gap, MicState,
        State, Chunk, Battery, Network, Thermal, ClockChange, Error,
    )
}


def parse_event(data: dict[str, Any]) -> Event:
    """Parse one events.jsonl object. Unknown types come back as a plain ``Event`` with extras kept."""
    cls = EVENT_TYPES.get(data.get("type", ""), Event)
    return cls.model_validate(data)


def dump(model: BaseModel) -> dict[str, Any]:
    """Wire form: aliases (``from``), no ``None`` values."""
    return model.model_dump(mode="json", by_alias=True, exclude_none=True)


# ---- trail -----------------------------------------------------------------------------------


class TrailPoint(_LocationFields):
    t_mono_ns: Annotated[int, Field(ge=0)]
    boot: Annotated[int, Field(ge=0)]
    tier: Literal["raw", "thinned"]


# ---- manifest -----------------------------------------------------------------------------


class ManifestTool(_Open):
    id: str
    version: str
    pipeline_id: str
    report_type_hint: str | None = None


class ManifestApp(_Open):
    package: str
    version_name: str
    version_code: int
    sdk_version: str


class ManifestDevice(_Open):
    device_id: str
    manufacturer: str
    model: str
    android_sdk: int
    page_size: int | None = None


class ManifestStart(_Open):
    trigger: Trigger
    mono_ns: int
    epoch: int
    frame: int
    pre_roll_ms: int
    speech_start_frame: int | None = None


class ManifestEnd(_Open):
    reason: Literal[
        "end_phrase", "silence_timeout", "max_duration", "button", "phone_call", "mic_lost",
        "storage", "battery", "thermal", "pause", "shift_stop", "process_death",
    ]
    mono_ns: int
    epoch: int
    frame: int
    speech_end_frame: int | None = None


class ChunkEntry(_Open):
    seq: Annotated[int, Field(ge=1)]
    file: Annotated[str, Field(pattern=r"^audio/[0-9]{4}\.flac$")]
    epoch: int
    start_frame: int
    frames: int
    bytes: int
    sha256: SHA256


class AudioRoute(_Open):
    epoch: int
    device_type: str
    device_name: str | None = None


class ManifestAudio(_Open):
    codec: Literal["flac"]
    sample_rate: Literal[16000]
    channels: Literal[1]
    bits: Literal[16]
    source: Literal["voice_recognition", "unprocessed", "mic"]
    chunk_ms: Literal[30000]
    chunks: Annotated[list[ChunkEntry], Field(min_length=1)]
    routes: list[AudioRoute] | None = None
    gaps_ms_total: Annotated[int, Field(ge=0)] | None = None


class EngineId(_Open):
    id: str | None = None
    model_id: str | None = None


class ManifestEngines(_Open):
    wake: EngineId
    vad: EngineId
    draft_asr: EngineId | None = None


class ManifestLocation(_Open):
    permission: Literal["fine", "coarse", "none"] | None = None
    services_on: bool | None = None
    trail_from_mono_ns: int | None = None
    trail_points: int | None = None


class FileRef(_Open):
    name: str
    bytes: int
    sha256: SHA256
    lines: int | None = None


class ManifestFiles(_Open):
    events: FileRef
    trail: FileRef | None = None
    draft: FileRef | None = None


class ManifestPrivacy(_Open):
    consent_notice_version: str
    retention_class: str
    legal_hold: bool | None = None


class ManifestEnc(BaseModel):
    """Hardened mode (10 §4.3, 12 R3, T5.7): the Session's data key wrapped for the org's upload key.
    Closed, unlike the other models: the server must not guess at an algorithm it doesn't know."""

    model_config = ConfigDict(extra="forbid", frozen=True)
    alg: Literal["HPKE-Base-P256-SHA256-AES256GCM"]
    kid: Annotated[str, Field(pattern=r"^[A-Za-z0-9_-]{43}$")]
    wrapped_dek: Annotated[str, Field(pattern=r"^[A-Za-z0-9_-]+$", max_length=4096)]
    dek_format: Literal["tink-keyset"]
    file_format: Literal["fve1"]


class ManifestSeal(BaseModel):
    """The seal sequence: the phone's per-registration counter and a hash link to the previous sealed
    manifest, so the server can see a Session that was sealed and then never arrived. Closed, like `enc`."""

    model_config = ConfigDict(extra="forbid", frozen=True)
    seq: Annotated[int, Field(ge=1)]
    prev_sha256: SHA256 | None
    sealed_utc_ms: Annotated[int, Field(ge=0)]

    @model_serializer(mode="wrap")
    def _keep_null_prev(self, handler):
        # `dump` drops None values, but the wire form always carries prev_sha256 (null for seq 1).
        return {**handler(self), "prev_sha256": self.prev_sha256}


class SessionManifest(_Open):
    schema_version: Literal["1.0"]
    session_id: ULID
    shift_id: ULID
    purpose: Literal["report", "slot_answer"]
    tool: ManifestTool
    app: ManifestApp
    device: ManifestDevice
    user_id: str
    tz: str
    boot: Annotated[int, Field(ge=0)]
    created_utc_ms: int
    start: ManifestStart
    end: ManifestEnd
    audio: ManifestAudio
    engines: ManifestEngines
    files: ManifestFiles
    privacy: ManifestPrivacy
    parent_report_id: str | None = None
    slot: str | None = None
    org_id: str | None = None
    locale: str | None = None
    duration_ms: Annotated[int, Field(ge=0)] | None = None
    urgent_hint: bool | None = None
    location: ManifestLocation | None = None
    integrity: dict[str, Any] | None = None
    enc: ManifestEnc | None = None
    seal: ManifestSeal | None = None

    def model_post_init(self, _: Any) -> None:
        if self.purpose == "slot_answer" and (self.parent_report_id is None or self.slot is None):
            raise ValueError("a slot_answer needs parent_report_id and slot")


def speech_end_utc_ms(m: SessionManifest) -> int:
    """When the speaker stopped, on the phone's wall clock (T5.18, 07 §7): the start of the end phrase, or
    the end of the recording when there is none. The phone and the server compute the same value from the
    manifest, so the latency each side reports (end of speech → draft report) starts at the same instant.

    The audio timeline is the clock: ``start.frame`` is the trigger, read at ``created_utc_ms`` (to within
    the few milliseconds the open takes). When the recorder restarted during the Session the frames of the
    two epochs don't compare, and the mono clock span stands in, less the end phrase.
    """
    rate, end = m.audio.sample_rate, m.end
    stop = end.frame if end.speech_end_frame is None else min(end.speech_end_frame, end.frame)
    if end.epoch == m.start.epoch:
        return m.created_utc_ms + max(0, stop - m.start.frame) * 1000 // rate
    span_ms = max(0, (end.mono_ns - m.start.mono_ns) // 1_000_000)
    tail_ms = max(0, end.frame - stop) * 1000 // rate
    return m.created_utc_ms + max(0, span_ms - tail_ms)

# ---- draft.json -------------------------------------------------------------------------------


class DraftEngine(_Open):
    id: Annotated[str, Field(max_length=128)]
    model_id: Annotated[str, Field(max_length=256)]


class DraftWord(_Open):
    w: Annotated[str, Field(min_length=1, max_length=128)]
    start_ms: Annotated[int, Field(ge=0)]
    end_ms: Annotated[int, Field(ge=0)]
    conf: Annotated[float, Field(ge=0, le=1)] | None = None


class DraftTranscript(_Open):
    """``draft.json`` (/schemas/draft-transcript, plan T5.17): the phone's on-device draft transcript.

    A preview from a small model, listed in the manifest's ``files.draft``. The server stores it and never
    extracts from it. Word times are ms from the first sample of the Session's audio.
    """

    schema_version: Literal["1.0"]
    session_id: ULID
    engine: DraftEngine
    created_utc_ms: Annotated[int, Field(ge=0)]
    audio_ms: Annotated[int, Field(ge=0)]
    text: Annotated[str, Field(max_length=200_000)]
    words: Annotated[list[DraftWord], Field(max_length=20_000)]
    compute_ms: Annotated[int, Field(ge=0)] | None = None


# ---- session open (PUT /sessions/{sid}) ----------------------------------------------------


class OpenAudio(_Open):
    """``audio`` as known at start: the manifest's without ``chunks`` and ``gaps_ms_total``."""

    codec: Literal["flac"]
    sample_rate: Literal[16000]
    channels: Literal[1]
    bits: Literal[16]
    source: Literal["voice_recognition", "unprocessed", "mic"]
    chunk_ms: Literal[30000]
    routes: list[AudioRoute] | None = None


class OpenLocation(_Open):
    permission: Literal["fine", "coarse", "none"] | None = None
    services_on: bool | None = None
    trail_from_mono_ns: int | None = None


class SessionOpen(_Open):
    """Body of ``PUT /sessions/{sid}`` (/schemas/session-open): the start-time subset of the manifest.

    Sent when the Session starts so chunks can upload while it records; the sealed
    :class:`SessionManifest` follows with finalize and must agree on :data:`IMMUTABLE_OPEN_FIELDS`.
    """

    schema_version: Literal["1.0"]
    session_id: ULID
    shift_id: ULID
    purpose: Literal["report", "slot_answer"]
    tool: ManifestTool
    app: ManifestApp
    device: ManifestDevice
    user_id: str
    tz: str
    boot: Annotated[int, Field(ge=0)]
    created_utc_ms: int
    start: ManifestStart
    engines: ManifestEngines
    privacy: ManifestPrivacy
    parent_report_id: str | None = None
    slot: str | None = None
    org_id: str | None = None
    locale: str | None = None
    urgent_hint: bool | None = None
    audio: OpenAudio | None = None
    location: OpenLocation | None = None

    def model_post_init(self, _: Any) -> None:
        if self.purpose == "slot_answer" and (self.parent_report_id is None or self.slot is None):
            raise ValueError("a slot_answer needs parent_report_id and slot")


#: Fields a sealed manifest must repeat unchanged from its :class:`SessionOpen` (09 §2.3 S1).
IMMUTABLE_OPEN_FIELDS = ("session_id", "shift_id", "purpose", "parent_report_id", "slot", "tool", "device", "user_id", "start")


def open_conflicts(opened: dict[str, Any], manifest: dict[str, Any]) -> list[str]:
    """Names of the immutable fields where a manifest (or a repeated open) disagrees with the open.

    Both arguments are wire dicts (``dump`` output), so unknown extra properties take part too.
    """
    return [k for k in IMMUTABLE_OPEN_FIELDS if opened.get(k) != manifest.get(k)]
