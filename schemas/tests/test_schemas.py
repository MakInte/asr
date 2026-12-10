"""T0.5: every schema is valid 2020-12, every example and fixture validates, and known-bad input fails."""
import copy
import json
from pathlib import Path

import pytest
from jsonschema import Draft202012Validator

ROOT = Path(__file__).resolve().parents[1]
EXAMPLES = ROOT / "examples"
FIXTURES = ROOT / "fixtures"


def load(name: str) -> dict:
    return json.loads((ROOT / f"{name}.schema.json").read_text())


def validator(name: str) -> Draft202012Validator:
    schema = load(name)
    Draft202012Validator.check_schema(schema)
    return Draft202012Validator(schema)


SCHEMAS = ["session-event", "session-manifest", "trail-point", "review-bundle"]


@pytest.mark.parametrize("name", SCHEMAS)
def test_schema_is_valid(name):
    validator(name)


def jsonl(path: Path):
    return [json.loads(line) for line in path.read_text().splitlines() if line.strip()]


SESSIONS = sorted(EXAMPLES.glob("session-*"))


@pytest.mark.parametrize("session", SESSIONS, ids=lambda p: p.name)
def test_session_package_validates(session):
    v = validator("session-event")
    events = jsonl(session / "events.jsonl")
    for e in events:
        v.validate(e)
    seqs = [e["seq"] for e in events]
    assert seqs == sorted(set(seqs)), "seq must be strictly increasing"
    validator("session-manifest").validate(json.loads((session / "manifest.json").read_text()))
    tv = validator("trail-point")
    for p in jsonl(session / "trail.jsonl"):
        tv.validate(p)


@pytest.mark.parametrize("fixture", sorted((FIXTURES / "review-bundle").glob("*.json")), ids=lambda p: p.stem)
def test_review_fixture_validates(fixture):
    validator("review-bundle").validate(json.loads(fixture.read_text()))


# ---- negative cases: the schema must actually constrain ------------------------------------

def first_event(type_: str) -> dict:
    for e in jsonl(SESSIONS[0] / "events.jsonl"):
        if e["type"] == type_:
            return e
    raise LookupError(type_)


def test_unknown_event_type_is_allowed():
    validator("session-event").validate({"v": 1, "seq": 0, "t_mono_ns": 1, "boot": 0, "type": "future_sensor", "x": 1})


@pytest.mark.parametrize("mutate", [
    lambda e: e.update(pre_roll_ms=2001),            # pre-roll is capped at 2 s (12 R1)
    lambda e: e.update(session_id="not-a-ulid"),
    lambda e: e.update(trigger="fcm"),               # nothing remote can start capture (12 R10)
    lambda e: e.pop("shift_id"),
])
def test_bad_session_start_fails(mutate):
    e = copy.deepcopy(first_event("session_start"))
    mutate(e)
    assert not validator("session-event").is_valid(e)


def test_location_out_of_range_fails():
    e = copy.deepcopy(first_event("location"))
    e["lat"] = 91
    assert not validator("session-event").is_valid(e)


def test_pin_without_point_fails():
    b = json.loads((FIXTURES / "review-bundle" / "hazard-pin.json").read_text())
    del b["reports"][0]["location"]["point"]
    assert not validator("review-bundle").is_valid(b)


def test_manifest_slot_answer_needs_parent():
    m = json.loads((SESSIONS[0] / "manifest.json").read_text())
    m["purpose"] = "slot_answer"
    assert not validator("session-manifest").is_valid(m)
