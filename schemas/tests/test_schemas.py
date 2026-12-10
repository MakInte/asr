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


SCHEMAS = ["session-event", "session-manifest", "session-open", "trail-point", "review-bundle"]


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
    manifest = json.loads((session / "manifest.json").read_text())
    validator("session-manifest").validate(manifest)
    opened = json.loads((session / "open.json").read_text())
    validator("session-open").validate(opened)
    # The open body is the start-time subset of the sealed manifest: every value it has agrees.
    for key, value in opened.items():
        if key in ("audio", "location"):
            assert value.items() <= manifest[key].items(), key
        else:
            assert value == manifest[key], key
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


# ---- session-open is a subset of the manifest, defined identically --------------------------

def test_session_open_properties_are_the_manifests():
    """Every session-open property is defined exactly as in the manifest (no drift), except the
    documented trims: audio without chunks/gaps_ms_total, location without trail_points."""
    manifest, opened = load("session-manifest"), load("session-open")
    trims = {"audio": {"chunks", "gaps_ms_total"}, "location": {"trail_points"}}
    for key, definition in opened["properties"].items():
        expected = copy.deepcopy(manifest["properties"][key])
        if key in trims:
            for k in trims[key]:
                expected["properties"].pop(k)
            expected["required"] = [r for r in expected.get("required", []) if r not in trims[key]]
            definition = {**definition, "required": definition.get("required", [])}
        assert definition == expected, key
    assert set(opened["required"]) <= set(manifest["required"])
    assert opened["if"] == manifest["if"] and opened["then"] == manifest["then"]
    # Nothing that only exists once the Session has ended.
    assert not {"end", "duration_ms", "files"} & set(opened["properties"])


def test_session_open_without_device_fails():
    o = json.loads((SESSIONS[0] / "open.json").read_text())
    del o["device"]
    assert not validator("session-open").is_valid(o)
