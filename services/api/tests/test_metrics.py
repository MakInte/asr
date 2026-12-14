"""Metrics (plan 13 T5.18): the API's end of speech → report latency, and the relay for the phone's metrics."""

from __future__ import annotations

import copy
import json
import time

import pytest
from fastapi.testclient import TestClient
from jsonschema import Draft202012Validator
from opentelemetry.sdk.metrics.export import InMemoryMetricReader

from fieldvoice_api.auth import StaticKeySource
from fieldvoice_api.main import create_app
from fieldvoice_api.observability import RelayUnavailable
from fieldvoice_api.telemetry import PHONE_METRICS, PhoneMetrics, check

from .conftest import SCHEMAS, Caller, events_ndjson, flac, jwks, make_settings, manifest
from .test_api import conforms, finalize, open_session, put_chunk, put_events
from .test_reports import result

EXAMPLE_BATCH = json.loads((SCHEMAS / "examples" / "phone-metrics.json").read_text())
SCHEMA = Draft202012Validator(json.loads((SCHEMAS / "phone-metrics.schema.json").read_text()))
# The example manifest: the end phrase starts 44.5 s after the trigger (fieldvoice-core test_conformance).
SPEECH_END_AFTER_CREATED_MS = 44_500


class FakeRelay:
    def __init__(self, configured: bool = True) -> None:
        self.configured, self.sent, self.down = configured, [], False

    async def forward(self, batch: dict) -> bool:
        if self.down:
            raise RelayUnavailable("collector: connection refused")
        self.sent.append(batch)
        return self.configured


@pytest.fixture(scope="module")
def reader():
    return InMemoryMetricReader()


@pytest.fixture(scope="module")
def relay():
    return FakeRelay()


@pytest.fixture(scope="module")
def mclient(pg, store, pushes, reader, relay):
    app = create_app(make_settings(pg, stub_reports=True), store=store, keys=StaticKeySource(jwks()), push=pushes,
                     metric_reader=reader, relay=relay)
    with TestClient(app) as c:
        yield c


@pytest.fixture
def mworker(mclient):
    return Caller(mclient)


@pytest.fixture(autouse=True)
def fresh_relay(relay):
    relay.sent.clear()
    relay.down = False


def points(reader: InMemoryMetricReader, name: str) -> list:
    """Every data point of `name` recorded so far (cumulative), across collections."""
    data = reader.get_metrics_data()
    if data is None:
        return []
    return [p for rm in data.resource_metrics for sm in rm.scope_metrics for m in sm.metrics if m.name == name
            for p in m.data.data_points]


def counts(reader: InMemoryMetricReader, name: str) -> dict[tuple, tuple[int, float]]:
    return {tuple(sorted(p.attributes.items())): (p.count, p.sum) for p in points(reader, name)}


def uploaded(c: Caller, created_utc_ms: int, urgent: bool = False) -> str:
    sid, opened, r = open_session(c, urgent=urgent)
    assert r.status_code == 201, r.text
    chunk = flac("m")
    assert put_chunk(c, sid, 1, chunk).status_code == 201
    assert put_events(c, sid, 1, events_ndjson()).status_code == 201
    m = manifest(opened, [chunk], events_ndjson())
    m["created_utc_ms"] = created_utc_ms
    assert finalize(c, sid, m).status_code == 200
    return sid


def delta(before: dict, after: dict, key: tuple) -> tuple[int, float]:
    b = before.get(key, (0, 0.0))
    a = after.get(key, (0, 0.0))
    return a[0] - b[0], a[1] - b[1]


NOT_URGENT = (("urgent", False),)


# ---- the API's own latency ---------------------------------------------------------------------


def test_speech_end_to_report_is_recorded_once_when_the_result_is_committed(mworker, reader):
    before_lat, before_e2e = counts(reader, "fv.speech_end_to_report"), counts(reader, "fv.session_e2e")
    spoke = int(time.time() * 1000) - 30_000
    sid = uploaded(mworker, spoke - SPEECH_END_AFTER_CREATED_MS)

    assert result(mworker, sid, "hazard-pin").status_code == 200
    after = counts(reader, "fv.speech_end_to_report")
    n, total = delta(before_lat, after, NOT_URGENT)
    assert n == 1
    assert 29.0 <= total <= 60.0, "about 30 s since the end of speech, in seconds"
    e2e = counts(reader, "fv.session_e2e")
    assert delta(before_e2e, e2e, (("outcome", "report"), ("urgent", False)))[0] == 1

    # A refetch returns the stored result: nothing new was committed.
    assert result(mworker, sid).status_code == 200
    assert counts(reader, "fv.speech_end_to_report") == after
    assert counts(reader, "fv.session_e2e") == e2e


def test_urgent_sessions_are_counted_apart(mworker, reader):
    before = counts(reader, "fv.speech_end_to_report")
    sid = uploaded(mworker, int(time.time() * 1000) - 10_000 - SPEECH_END_AFTER_CREATED_MS, urgent=True)
    assert result(mworker, sid, "hazard-urgent").status_code == 200
    assert delta(before, counts(reader, "fv.speech_end_to_report"), (("urgent", True),))[0] == 1


def test_a_result_before_finalize_has_no_end_of_speech(mworker, reader):
    before_lat, before_e2e = counts(reader, "fv.speech_end_to_report"), counts(reader, "fv.session_e2e")
    sid, _, r = open_session(mworker)
    assert r.status_code == 201
    assert result(mworker, sid, "hazard-pin").status_code == 200
    assert counts(reader, "fv.speech_end_to_report") == before_lat
    assert counts(reader, "fv.session_e2e") == before_e2e


def test_a_phone_clock_ahead_of_the_server_is_not_recorded_as_a_negative_latency(mworker, reader):
    before_lat, before_e2e = counts(reader, "fv.speech_end_to_report"), counts(reader, "fv.session_e2e")
    sid = uploaded(mworker, int(time.time() * 1000) + 600_000)
    assert result(mworker, sid, "hazard-pin").status_code == 200
    assert counts(reader, "fv.speech_end_to_report") == before_lat
    assert delta(before_e2e, counts(reader, "fv.session_e2e"), (("outcome", "report"), ("urgent", False)))[0] == 1


def test_no_metric_carries_a_session_org_or_user():
    """09 §8: IDs are span attributes, never metric labels. The instruments' attribute keys, all of them."""
    from datetime import UTC, datetime

    from fieldvoice_api.observability import Metrics

    seen: list[dict] = []

    class Spy:
        def record(self, value, attrs):
            seen.append(attrs)

    m = Metrics()
    m.speech_end_to_report = m.session_e2e = Spy()
    raw = json.loads((SCHEMAS / "examples" / next(p.name for p in (SCHEMAS / "examples").glob("session-*"))
                      / "manifest.json").read_text())
    session = {"id": raw["session_id"], "org_id": "A", "user_id": "u", "urgent": True, "manifest": raw,
               "finalized_at": datetime.now(UTC)}
    m.report_committed(session, "a transcript-like outcome", datetime.now(UTC))
    assert seen and all(set(a) <= {"urgent", "outcome"} for a in seen)
    assert all(v in (True, False, "report", "answer", "command", "empty", "other") for a in seen for v in a.values())


# ---- the phone's metrics -----------------------------------------------------------------------


def post(c: Caller, body, creds: str = "upload", content_type: str = "application/json"):
    data = body if isinstance(body, bytes) else json.dumps(body).encode()
    return c.client.post("/api/v1/telemetry/metrics", content=data,
                         headers={**getattr(c, creds), "Content-Type": content_type})


def test_a_phone_batch_is_forwarded_as_parsed(mworker, relay):
    r = post(mworker, EXAMPLE_BATCH)
    assert r.status_code == 202, r.text
    conforms(r.json(), "MetricsReceipt")
    assert r.json() == {"points": 4, "forwarded": True}
    assert relay.sent == [EXAMPLE_BATCH]
    assert post(mworker, EXAMPLE_BATCH, creds="read").status_code == 202, "either credential"


def test_without_a_collector_the_batch_is_dropped(mworker, relay):
    relay.configured = False
    try:
        r = post(mworker, EXAMPLE_BATCH)
    finally:
        relay.configured = True
    assert r.status_code == 202 and r.json()["forwarded"] is False


def test_a_collector_down_is_503_so_the_phone_retries(mworker, relay):
    relay.down = True
    r = post(mworker, EXAMPLE_BATCH)
    assert r.status_code == 503 and r.json()["code"] == "dependency_unavailable"
    assert r.headers["Retry-After"]


def test_media_type_size_and_auth(mworker, relay):
    assert post(mworker, EXAMPLE_BATCH, content_type="text/plain").status_code == 415
    assert post(mworker, b"{" + b" " * (300 * 1024) + b"}").status_code == 413
    assert post(mworker, b"not json").status_code == 400
    assert mworker.client.post("/api/v1/telemetry/metrics", json=EXAMPLE_BATCH).status_code == 401
    assert relay.sent == []


def _metric(m: dict, name: str) -> dict:
    return next(x for x in m["resourceMetrics"][0]["scopeMetrics"][0]["metrics"] if x["name"] == name)


def _point(m: dict, name: str = "fv.phone.speech_end_to_report") -> dict:
    return _metric(m, name)["histogram"]["dataPoints"][0]


CONTENT = [
    # What a careless caller could try to smuggle through: text, IDs, coordinates, people.
    lambda m: _point(m)["attributes"].append({"key": "transcript", "value": {"stringValue": "pole down on 5th"}}),
    lambda m: _point(m).__setitem__("attributes", [{"key": "urgent", "value": {"stringValue": "pole down"}}]),
    lambda m: _point(m).__setitem__("attributes", [{"key": "session_id", "value": {"boolValue": True}}]),
    lambda m: _point(m).__setitem__("attributes", [{"key": "lat", "value": {"doubleValue": 41.92031}}]),
    lambda m: _point(m, "fv.phone.shift_duration")["attributes"].append({"key": "urgent", "value": {"boolValue": True}}),
    lambda m: _point(m).__setitem__("exemplars", [{"asDouble": 1.0, "spanId": "abc"}]),
    lambda m: _metric(m, "fv.phone.upload_queue_lag").__setitem__("name", "fv.phone.where_i_was"),
    lambda m: _metric(m, "fv.phone.upload_queue_lag").__setitem__("description", "worker said: pole down"),
    lambda m: _metric(m, "fv.phone.upload_queue_lag").__setitem__("unit", "s"),
    lambda m: _metric(m, "fv.phone.upload_queue_lag").update(gauge={"dataPoints": []}),
    lambda m: m["resourceMetrics"][0]["resource"]["attributes"].append({"key": "user.name", "value": {"stringValue": "sam"}}),
    lambda m: m["resourceMetrics"][0]["resource"]["attributes"][1]["value"].__setitem__("stringValue", "0.1 by Sam Doe"),
    lambda m: m["resourceMetrics"][0]["resource"]["attributes"][0]["value"].__setitem__("stringValue", "other-app"),
    lambda m: m["resourceMetrics"][0]["scopeMetrics"][0]["scope"].__setitem__("name", "free text here"),
    lambda m: m["resourceMetrics"][0].__setitem__("schemaUrl", "https://example.invalid/sam"),
]
INCONSISTENT = [
    lambda m: _point(m).__setitem__("count", 2),
    lambda m: _point(m).__setitem__("count", "3"),
    lambda m: _point(m).__setitem__("sum", -1),
    lambda m: _point(m)["bucketCounts"].pop(),
    lambda m: _point(m)["explicitBounds"].reverse(),
    lambda m: _point(m).__setitem__("startTimeUnixNano", "1865390050000000000"),
    lambda m: _point(m).__setitem__("min", 1e9),
    lambda m: _metric(m, "fv.phone.upload_queue_lag")["histogram"].__setitem__("aggregationTemporality", 2),
]


@pytest.mark.parametrize("mutate", CONTENT + INCONSISTENT)
def test_a_batch_that_could_carry_content_or_does_not_add_up_is_refused(mworker, relay, mutate):
    bad = copy.deepcopy(EXAMPLE_BATCH)
    mutate(bad)
    r = post(mworker, bad)
    assert r.status_code == 422, r.text
    assert r.json()["code"] == "schema_invalid_fields"
    assert relay.sent == []


@pytest.mark.parametrize("mutate", CONTENT)
def test_the_models_refuse_what_the_schema_refuses(mutate):
    bad = copy.deepcopy(EXAMPLE_BATCH)
    mutate(bad)
    assert list(SCHEMA.iter_errors(bad))
    try:
        batch = PhoneMetrics.model_validate(bad)
    except ValueError:
        return
    assert check(batch), "accepted by the models: check() must refuse it"


def test_the_models_know_exactly_the_schemas_metrics():
    names = [m["properties"]["name"]["const"] for m in SCHEMA.schema["$defs"]["metric"]["oneOf"]]
    units = [m["properties"]["unit"]["const"] for m in SCHEMA.schema["$defs"]["metric"]["oneOf"]]
    assert list(PHONE_METRICS) == names
    assert [u for u, _ in PHONE_METRICS.values()] == units
