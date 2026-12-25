"""T0.6: the pydantic models agree with /schemas, mirroring apps/android core-model's SchemaConformanceTest.

1. Every shared example parses and dumps back to the same JSON (lossless on the golden corpus).
2. Everything dumped validates against the schema.
3. Python knows exactly the event types the schema defines.

Kotlin passes the same three checks on the same files, so Kotlin -> Python -> Kotlin is lossless
for everything in the corpus.
"""

import json
from decimal import Decimal
from pathlib import Path

import pytest
from jsonschema import Draft202012Validator
from pydantic import ValidationError

from fieldvoice_core.review import ReviewBundle
from fieldvoice_core.session import EVENT_TYPES, DraftTranscript, Event, SessionManifest, SessionOpen, TrailPoint, dump, open_conflicts, parse_event, speech_end_utc_ms

SCHEMAS = Path(__file__).resolve().parents[3] / "schemas"
SESSIONS = sorted((SCHEMAS / "examples").glob("session-*"))
FIXTURES = sorted((SCHEMAS / "fixtures" / "review-bundle").glob("*.json"))


def validator(name: str) -> Draft202012Validator:
    return Draft202012Validator(json.loads((SCHEMAS / f"{name}.schema.json").read_text()))


def jsonl(path: Path) -> list[dict]:
    return [json.loads(line) for line in path.read_text().splitlines() if line.strip()]


def normal(x):
    """Semantic JSON equality: null == absent, numbers compare by value."""
    if isinstance(x, dict):
        return {k: normal(v) for k, v in x.items() if v is not None}
    if isinstance(x, list):
        return [normal(v) for v in x]
    if isinstance(x, bool) or not isinstance(x, (int, float)):
        return x
    return Decimal(str(x)).normalize()


def test_corpus_exists():
    assert SESSIONS and FIXTURES


@pytest.mark.parametrize("session", SESSIONS, ids=lambda p: p.name)
def test_events_round_trip(session):
    v = validator("session-event")
    for raw in jsonl(session / "events.jsonl"):
        out = dump(parse_event(raw))
        assert normal(out) == normal(raw)
        v.validate(out)


def test_unknown_event_kept_verbatim():
    raw = {"v": 1, "seq": 3, "t_mono_ns": 5, "boot": 1, "type": "ext.fieldcrew.truck_ignition", "on": True}
    e = parse_event(raw)
    assert type(e) is Event
    assert dump(e) == raw


@pytest.mark.parametrize("session", SESSIONS, ids=lambda p: p.name)
def test_trail_round_trips(session):
    v = validator("trail-point")
    for raw in jsonl(session / "trail.jsonl"):
        out = dump(TrailPoint.model_validate(raw))
        assert normal(out) == normal(raw)
        v.validate(out)


@pytest.mark.parametrize("session", SESSIONS, ids=lambda p: p.name)
def test_manifest_round_trips(session):
    raw = json.loads((session / "manifest.json").read_text())
    out = dump(SessionManifest.model_validate(raw))
    assert normal(out) == normal(raw)
    validator("session-manifest").validate(out)


@pytest.mark.parametrize("session", SESSIONS, ids=lambda p: p.name)
def test_session_open_round_trips_and_matches_its_manifest(session):
    raw = json.loads((session / "open.json").read_text())
    out = dump(SessionOpen.model_validate(raw))
    assert normal(out) == normal(raw)
    validator("session-open").validate(out)
    manifest = dump(SessionManifest.model_validate_json((session / "manifest.json").read_text()))
    assert open_conflicts(out, manifest) == []
    assert open_conflicts(out, {**manifest, "tool": {**manifest["tool"], "id": "other"}}) == ["tool"]


@pytest.mark.parametrize("fixture", FIXTURES, ids=lambda p: p.stem)
def test_review_fixture_round_trips(fixture):
    raw = json.loads(fixture.read_text())
    out = dump(ReviewBundle.model_validate(raw))
    assert normal(out) == normal(raw)
    validator("review-bundle").validate(out)


def test_python_knows_exactly_the_schema_event_types():
    schema = json.loads((SCHEMAS / "session-event.schema.json").read_text())
    schema_types = {rule["if"]["properties"]["type"]["const"] for rule in schema["allOf"]}
    assert set(EVENT_TYPES) == schema_types


def test_models_reject_what_the_schema_rejects():
    start = next(e for e in jsonl(SESSIONS[0] / "events.jsonl") if e["type"] == "session_start")
    with pytest.raises(ValidationError):
        parse_event({**start, "pre_roll_ms": 2001})
    with pytest.raises(ValidationError):
        parse_event({**start, "trigger": "fcm"})
    bundle = json.loads((SCHEMAS / "fixtures" / "review-bundle" / "hazard-pin.json").read_text())
    del bundle["reports"][0]["location"]["point"]
    with pytest.raises(ValidationError):
        ReviewBundle.model_validate(bundle)


ENC = {"alg": "HPKE-Base-P256-SHA256-AES256GCM", "kid": "A" * 43, "wrapped_dek": "BKx_-9", "dek_format": "tink-keyset",
       "file_format": "fve1"}


def test_manifest_enc_block_round_trips_and_validates():
    """T5.7: the hardened-mode `enc` block (12 R3)."""
    raw = {**json.loads((SESSIONS[0] / "manifest.json").read_text()), "enc": ENC}
    out = dump(SessionManifest.model_validate(raw))
    assert out["enc"] == ENC
    validator("session-manifest").validate(out)


@pytest.mark.parametrize("bad", [{"alg": "ECIES"}, {"kid": "short"}, {"wrapped_dek": "a+b="}, {"dek_format": "raw"},
                                 {"extra": 1}])
def test_manifest_enc_block_rejects_what_the_schema_rejects(bad):
    raw = {**json.loads((SESSIONS[0] / "manifest.json").read_text()), "enc": {**ENC, **bad}}
    with pytest.raises(ValidationError):
        SessionManifest.model_validate(raw)
    assert list(validator("session-manifest").iter_errors(raw))


@pytest.mark.parametrize("session", SESSIONS, ids=lambda p: p.name)
def test_draft_round_trips(session):
    """T5.17: draft.json."""
    raw = json.loads((session / "draft.json").read_text())
    out = dump(DraftTranscript.model_validate(raw))
    assert normal(out) == normal(raw)
    validator("draft-transcript").validate(out)


def test_draft_rejects_what_the_schema_rejects():
    raw = json.loads((SESSIONS[0] / "draft.json").read_text())
    for bad in ({**raw, "schema_version": "2.0"}, {**raw, "words": [{**raw["words"][0], "conf": 1.5}]},
                {**raw, "words": [{**raw["words"][0], "w": ""}]}, {k: v for k, v in raw.items() if k != "engine"}):
        with pytest.raises(ValidationError):
            DraftTranscript.model_validate(bad)
        assert list(validator("draft-transcript").iter_errors(bad))


SPEECH_END_EXAMPLE_UTC_MS = 1765390044500  # Kotlin's SessionTimingTest checks the same value


def test_speech_end_of_the_example_manifest():
    """T5.18: created + (end phrase start − trigger frame) at 16 kHz = + 712 000 frames = + 44.5 s."""
    m = SessionManifest.model_validate(json.loads((SESSIONS[0] / "manifest.json").read_text()))
    assert speech_end_utc_ms(m) == SPEECH_END_EXAMPLE_UTC_MS


@pytest.mark.parametrize("end_patch, expected", [
    ({"speech_end_frame": None}, 1765390046100),                  # no end phrase: the end of the recording
    ({"speech_end_frame": 1940800 + 16000}, 1765390046100),       # a phrase after the end: the end
    ({"speech_end_frame": 0}, 1765390000000),                     # never before the trigger
    # Another epoch: the mono span (46.1 s) less the end phrase (1.6 s).
    ({"epoch": 1, "mono_ns": 81234567890123 + 46_100_000_000}, 1765390044500),
    ({"epoch": 1, "mono_ns": 81234567890123 - 5}, 1765390000000),  # an end before the start: no span
])
def test_speech_end_edges(end_patch, expected):
    raw = json.loads((SESSIONS[0] / "manifest.json").read_text())
    raw["end"].update(end_patch)
    raw["end"] = {k: v for k, v in raw["end"].items() if v is not None}
    assert speech_end_utc_ms(SessionManifest.model_validate(raw)) == expected


SEAL = {"seq": 1, "prev_sha256": None, "sealed_utc_ms": 1765843200000}


@pytest.mark.parametrize("seal", [SEAL, {**SEAL, "seq": 2, "prev_sha256": "a" * 64}])
def test_manifest_seal_round_trips_and_validates(seal):
    """The seal sequence; prev_sha256 stays on the wire as null for the first seal."""
    raw = {**json.loads((SESSIONS[0] / "manifest.json").read_text()), "seal": seal}
    out = dump(SessionManifest.model_validate(raw))
    assert out["seal"] == seal
    validator("session-manifest").validate(out)


@pytest.mark.parametrize("bad", [{"seq": 0}, {"prev_sha256": "A" * 64}, {"sealed_utc_ms": -1}, {"extra": 1}])
def test_manifest_seal_rejects_what_the_schema_rejects(bad):
    raw = {**json.loads((SESSIONS[0] / "manifest.json").read_text()), "seal": {**SEAL, **bad}}
    with pytest.raises(ValidationError):
        SessionManifest.model_validate(raw)
    assert list(validator("session-manifest").iter_errors(raw))
