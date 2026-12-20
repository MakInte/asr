"""T0.5: every schema is valid 2020-12, every example and fixture validates, and known-bad input fails."""
import copy
import hashlib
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


SCHEMAS = ["session-event", "session-manifest", "session-open", "trail-point", "review-bundle", "draft-transcript",
           "phone-metrics", "support-ticket", "template", "drill-scenario"]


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
    draft = session / "draft.json"
    if draft.exists():
        d = json.loads(draft.read_text())
        validator("draft-transcript").validate(d)
        assert d["session_id"] == manifest["session_id"]
        assert d["engine"] == manifest["engines"]["draft_asr"]
        ref = manifest["files"]["draft"]
        body = draft.read_bytes()
        assert (ref["name"], ref["bytes"], ref["sha256"]) == ("draft.json", len(body), hashlib.sha256(body).hexdigest())
        assert d["text"] == " ".join(w["w"] for w in d["words"])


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


# ---- review fixtures cover every case the phone reviews (plan 13 T4.1) ------------------------

REVIEW_FIXTURES = {p.stem: json.loads(p.read_text()) for p in sorted((FIXTURES / "review-bundle").glob("*.json"))}
REPORTS = [(name, r) for name, b in REVIEW_FIXTURES.items() for r in b["reports"]]


def test_review_fixtures_cover_every_verdict_and_policy():
    verdicts = {r["location"]["verdict"] for _, r in REPORTS if "location" in r}
    assert verdicts == {"pin", "cloud", "candidates", "corridor", "unresolved"}
    assert {r["review_policy"]["kind"] for _, r in REPORTS} == {"implicit", "explicit", "ask_slot", "screen_only", "answer"}
    assert any(r["urgent"] and r["review_state"] == "machine_draft" for _, r in REPORTS)  # urgent, unconfirmed
    assert any(r.get("auto_accept_eligible") and r["review_policy"]["kind"] == "implicit" for _, r in REPORTS)
    answers = [b["answer"] for b in REVIEW_FIXTURES.values() if b["session"]["outcome"] == "answer"]
    assert any(a["covered"] and a["citations"] for a in answers)
    assert any(a["refused"] and not a["covered"] and a["answer"] is None for a in answers)


def _points(loc):
    if "point" in loc:
        yield loc["point"]["coordinates"]
    for c in loc.get("candidates", []):
        yield c["coordinates"]
    if "corridor" in loc:
        yield from loc["corridor"]["coordinates"]
    for region in ("region68", "region95"):
        if region in loc:
            for ring in loc[region]["coordinates"]:
                assert ring[0] == ring[-1], "polygon rings must be closed"
                yield from ring


@pytest.mark.parametrize(("name", "report"), REPORTS, ids=[f"{n}:{r['id']}" for n, r in REPORTS])
def test_review_fixture_geometry_is_lon_lat_in_the_us(name, report):
    for lon, lat in _points(report.get("location", {})):
        assert -125 <= lon <= -66 and 24 <= lat <= 50, (name, lon, lat)  # US pilot (ADR-0001), [lon, lat]
    loc = report.get("location", {})
    if "region68" in loc and "radius68_m" in loc and "radius95_m" in loc:
        assert loc["radius68_m"] < loc["radius95_m"]


# ---- draft.json (T5.17) ----------------------------------------------------------------------

def example_draft() -> dict:
    return json.loads((SESSIONS[0] / "draft.json").read_text())


@pytest.mark.parametrize("mutate", [
    lambda d: d.pop("engine"),
    lambda d: d.update(schema_version="2.0"),
    lambda d: d["words"][0].update(w=""),
    lambda d: d["words"][0].update(conf=1.5),
    lambda d: d["words"][0].update(start_ms=-1),
    lambda d: d["words"][0].pop("end_ms"),
])
def test_bad_draft_fails(mutate):
    d = example_draft()
    mutate(d)
    assert not validator("draft-transcript").is_valid(d)


# ---- phone metrics (T5.18) --------------------------------------------------------------------

PHONE_METRICS = json.loads((EXAMPLES / "phone-metrics.json").read_text())


def test_phone_metrics_example_validates():
    validator("phone-metrics").validate(PHONE_METRICS)
    names = [m["name"] for m in PHONE_METRICS["resourceMetrics"][0]["scopeMetrics"][0]["metrics"]]
    assert names == ["fv.phone.speech_end_to_report", "fv.phone.upload_queue_lag", "fv.phone.shift_battery_used",
                     "fv.phone.shift_duration"], "the example shows every metric the schema allows"


def _metric(m: dict, name: str) -> dict:
    return next(x for x in m["resourceMetrics"][0]["scopeMetrics"][0]["metrics"] if x["name"] == name)


def _first_point(m: dict, name: str = "fv.phone.speech_end_to_report") -> dict:
    return _metric(m, name)["histogram"]["dataPoints"][0]


@pytest.mark.parametrize("mutate", [
    # Content has nowhere to go: no free-text attribute, no unknown key, no string value.
    lambda m: _first_point(m)["attributes"].append({"key": "transcript", "value": {"stringValue": "pole down"}}),
    lambda m: _first_point(m).__setitem__("attributes", [{"key": "urgent", "value": {"stringValue": "true"}}]),
    lambda m: _first_point(m).__setitem__("attributes", [{"key": "session_id", "value": {"boolValue": True}}]),
    lambda m: _first_point(m, "fv.phone.shift_duration")["attributes"].append(
        {"key": "urgent", "value": {"boolValue": True}}),
    lambda m: _first_point(m, "fv.phone.shift_battery_used").__setitem__(
        "attributes", [{"key": "urgent", "value": {"boolValue": True}}]),
    lambda m: _first_point(m).__setitem__("exemplars", [{"asDouble": 1.0}]),
    # A closed list of metrics, each with its unit.
    lambda m: _metric(m, "fv.phone.upload_queue_lag").__setitem__("name", "fv.phone.where_i_was"),
    lambda m: _metric(m, "fv.phone.upload_queue_lag").__setitem__("unit", "s"),
    lambda m: _metric(m, "fv.phone.upload_queue_lag").__setitem__("description", "free text"),
    lambda m: _metric(m, "fv.phone.upload_queue_lag")["histogram"].__setitem__("aggregationTemporality", 2),
    lambda m: _metric(m, "fv.phone.upload_queue_lag").update(gauge={"dataPoints": []}),
    # Resource: no identity of the phone or its user.
    lambda m: m["resourceMetrics"][0]["resource"]["attributes"].append(
        {"key": "device.id", "value": {"stringValue": "abc"}}),
    lambda m: m["resourceMetrics"][0]["resource"]["attributes"][1]["value"].__setitem__(
        "stringValue", "0.1.0 built by Sam"),
    lambda m: m["resourceMetrics"][0]["resource"]["attributes"][0]["value"].__setitem__("stringValue", "other-app"),
    lambda m: _first_point(m).__setitem__("count", 2),
    lambda m: _first_point(m).__setitem__("sum", -1),
])
def test_bad_phone_metrics_fail(mutate):
    bad = copy.deepcopy(PHONE_METRICS)
    mutate(bad)
    assert list(validator("phone-metrics").iter_errors(bad)), "should be invalid"


# ---- support ticket (T6.21) -------------------------------------------------------------------

SUPPORT_TICKET = json.loads((EXAMPLES / "support-ticket.json").read_text())


def test_support_ticket_example_validates():
    validator("support-ticket").validate(SUPPORT_TICKET)


@pytest.mark.parametrize("mutate", [
    # No room for content or identity: unknown keys are refused at the top and in the queue counts.
    lambda t: t.__setitem__("transcript", "pole down on Main"),
    lambda t: t.__setitem__("audio", "ZkxhQw=="),
    lambda t: t.__setitem__("location", {"lat": 40.0, "lon": -105.0}),
    lambda t: t.__setitem__("session_id", "01JF3Z8Q4K7M2N5P8R1S3T6V9W"),
    lambda t: t.__setitem__("device_id", "abc"),
    lambda t: t["queue"].__setitem__("last_session", "01JF3Z8Q4K7M2N5P8R1S3T6V9W"),
    lambda t: t["logs"].append({"line": "structured"}),
    lambda t: t.__setitem__("logs", ["x"] * 201),
    lambda t: t.__setitem__("description", ""),
    lambda t: t.__setitem__("app_version", "0.1.0 built by Sam"),
    lambda t: t.__setitem__("os_version", "Android 15"),
    lambda t: t["queue"].__setitem__("chunks_pending", -1),
    lambda t: t.pop("queue"),
])
def test_bad_support_ticket_fails(mutate):
    bad = copy.deepcopy(SUPPORT_TICKET)
    mutate(bad)
    assert list(validator("support-ticket").iter_errors(bad)), "should be invalid"


TEMPLATES = sorted((EXAMPLES / "templates").glob("*.json"))


@pytest.mark.parametrize("path", TEMPLATES, ids=lambda p: p.name)
def test_template_examples_validate(path):
    validator("template").validate(json.loads(path.read_text()))


def test_the_drill_scenario_example_validates_and_is_synthetic():
    sc = json.loads((EXAMPLES / "drill-scenario.json").read_text())
    validator("drill-scenario").validate(sc)
    assert sc["synthetic"] is True


@pytest.mark.parametrize("bad", [
    {"version": 1, "name": "x", "calls": []},                                                    # no calls
    {"version": 1, "name": "x", "synthetic": False, "calls": [
        {"id": "a", "part": "p", "at_s": 0, "point": [0, 0], "say": "x"}]},                     # not synthetic
    {"version": 1, "name": "x", "calls": [{"id": "a", "part": "P", "at_s": 0, "point": [0, 0], "say": "x"}]},
    {"version": 1, "name": "x", "calls": [{"id": "a", "part": "p", "at_s": 0, "point": [0, 91], "say": "x"}]},
])
def test_bad_drill_scenarios_are_refused(bad):
    assert list(validator("drill-scenario").iter_errors(bad))


@pytest.mark.parametrize("bad", [
    {"items": []},
    {"items": [{"id": "x", "text": "X", "kind": "choice"}]},                               # no choices
    {"items": [{"id": "x", "text": "X", "kind": "check", "choices": ["a", "b"]}]},          # choices on a check
    {"items": [{"id": "x", "text": "X", "kind": "text", "unit": "ft"}]},                    # unit on text
    {"items": [{"id": "X!", "text": "X", "kind": "check"}]},
    {"items": [{"id": "x", "text": "X", "kind": "signature"}]},
    {"items": [{"id": "x", "text": "X", "kind": "check"}], "audio": "x"},
])
def test_bad_templates_fail(bad):
    assert list(validator("template").iter_errors(bad))
