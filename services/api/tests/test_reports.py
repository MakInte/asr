"""Stub report endpoint, confirmations and revisions (plan 13 T4.1, 09 §2.3 S9/R4/R5, §4.7)."""

from __future__ import annotations

import json

import pytest
import yaml
from jsonschema import Draft202012Validator
from referencing import Registry, Resource

from fieldvoice_api.settings import Settings
from fieldvoice_api.stub import FixtureCatalog

from .conftest import SCHEMAS, URGENT_LIMIT, Caller, digest, mint, open_body, ulid
from .test_api import open_session

FIXTURE_DIR = SCHEMAS / "fixtures" / "review-bundle"
FIXTURES = sorted(p.stem for p in FIXTURE_DIR.glob("*.json"))
BUNDLE_SCHEMA = json.loads((SCHEMAS / "review-bundle.schema.json").read_text())
BUNDLE = Draft202012Validator(BUNDLE_SCHEMA)
REPORT = Draft202012Validator({"$ref": "urn:fieldvoice:schema:review-bundle:1#/$defs/report"},
                              registry=Registry().with_resource(BUNDLE_SCHEMA["$id"], Resource.from_contents(BUNDLE_SCHEMA)))
SPEC = yaml.safe_load((SCHEMAS / "openapi.yaml").read_text())


def fixture(name: str) -> dict:
    return json.loads((FIXTURE_DIR / f"{name}.json").read_text())


def result(c: Caller, sid: str, name: str | None = None):
    headers = {**c.read, **({"X-Stub-Fixture": name} if name else {})}
    return c.client.get(f"/api/v1/sessions/{sid}/result", headers=headers)


def stub_report(c: Caller, name: str, urgent: bool = False) -> tuple[str, dict]:
    sid, _, r = open_session(c, urgent=urgent)
    assert r.status_code == 201, r.text
    r = result(c, sid, name)
    assert r.status_code == 200, r.text
    return sid, r.json()["reports"][0]


def confirm(c: Caller, rid: str, version: int | str | None, action: str = "confirm", channel: str = "voice",
            key: str | None = None):
    headers = dict(c.read)
    if version is not None:
        headers["If-Match"] = version if isinstance(version, str) else f'"{version}"'
    if key:
        headers["Idempotency-Key"] = key
    return c.client.post(f"/api/v1/reports/{rid}/confirmations", headers=headers,
                         json={"action": action, "channel": channel})


def revise(c: Caller, rid: str, version: int, *ops: dict, key: str | None = None):
    headers = {**c.read, "If-Match": f'"{version}"', **({"Idempotency-Key": key} if key else {})}
    return c.client.post(f"/api/v1/reports/{rid}/revisions", headers=headers, json={"reason": "worker_edit", "ops": list(ops)})


def conforms(body, component: str) -> None:
    Draft202012Validator({"$ref": f"#/components/schemas/{component}", "components": SPEC["components"]}).validate(body)


@pytest.fixture
def sworker(stub_client):
    return Caller(stub_client)


@pytest.fixture
def supervisor(stub_client):
    return Caller(stub_client, roles=("supervisor",))


# ---- stub result -----------------------------------------------------------------------------

def test_stub_mode_is_off_by_default(worker):
    assert Settings().stub_reports is False
    sid, _, _ = open_session(worker)
    r = result(worker, sid, "cloud")
    assert r.status_code == 200 and r.json()["reports"] == [] and "x-stub-fixture" not in r.headers


@pytest.mark.parametrize("name", FIXTURES)
def test_header_picks_the_fixture_with_the_session_id_substituted(sworker, name):
    sid, _, _ = open_session(sworker)
    r = result(sworker, sid, name)
    assert r.status_code == 200, r.text
    body = r.json()
    BUNDLE.validate(body)
    assert r.headers["x-stub-fixture"] == name
    want = fixture(name)
    assert body["session"] == {**want["session"], "id": sid}
    assert body["transcript"] == want["transcript"] and body["answer"] == want["answer"]
    assert len(body["reports"]) == len(want["reports"])
    for got, exp in zip(body["reports"], want["reports"], strict=True):
        assert got["id"].startswith("rpt_") and got["id"] != exp["id"] and got["version"] == 1
        assert {**got, "id": exp["id"]} == exp


def test_round_robin_gives_each_new_session_the_next_fixture(sworker):
    seen = []
    for _ in range(len(FIXTURES)):
        sid, _, _ = open_session(sworker)
        seen.append(result(sworker, sid).headers["x-stub-fixture"])
    assert sorted(seen) == FIXTURES


def test_the_first_pick_sticks_and_reports_keep_their_ids(sworker):
    sid, _, _ = open_session(sworker)
    first = result(sworker, sid, "corridor").json()
    again = result(sworker, sid, "cloud")
    assert again.headers["x-stub-fixture"] == "corridor" and again.json() == first


def test_rotation_limits_the_round_robin_and_the_header_still_picks_any():
    catalog = FixtureCatalog(FIXTURE_DIR, ["hazard-urgent"])
    assert [catalog.pick(None) for _ in range(3)] == ["hazard-urgent"] * 3
    assert catalog.pick("cloud") == "cloud"
    assert FixtureCatalog(FIXTURE_DIR).rotation == FIXTURES
    assert Settings(stub_rotation=" hazard-urgent, cloud ,").stub_rotation_names == ["hazard-urgent", "cloud"]
    with pytest.raises(RuntimeError, match="unknown fixtures"):
        FixtureCatalog(FIXTURE_DIR, ["nope"])


def test_unknown_fixture_is_400(sworker):
    sid, _, _ = open_session(sworker)
    r = result(sworker, sid, "nope")
    assert (r.status_code, r.json()["code"]) == (400, "invalid_request")


# ---- confirmations (R4) ----------------------------------------------------------------------

def test_confirm_bumps_the_version_and_returns_the_report(sworker, superuser):
    sid, rpt = stub_report(sworker, "hazard-pin")
    r = confirm(sworker, rpt["id"], 1)
    assert r.status_code == 200, r.text
    REPORT.validate(r.json())
    assert r.json()["review_state"] == "confirmed" and r.json()["version"] == 2 and r.headers["etag"] == '"2"'
    assert result(sworker, sid).json()["reports"][0] == r.json()
    # confirming again is a no-op: same version
    again = confirm(sworker, rpt["id"], 2)
    assert again.status_code == 200 and again.json()["version"] == 2
    logged = superuser.execute("SELECT action, detail->>'version' FROM app.audit_event WHERE subject = %s",
                               (rpt["id"],)).fetchall()
    assert logged == [("report.confirmation", "2")]


def test_stale_if_match_is_412_with_the_current_report(sworker):
    _, rpt = stub_report(sworker, "cloud")
    assert confirm(sworker, rpt["id"], 1, "location_ok").status_code == 200
    r = confirm(sworker, rpt["id"], 1)
    assert (r.status_code, r.json()["code"]) == (412, "version_conflict")
    assert r.json()["current_version"] == 2 and r.json()["report"]["version"] == 2 and r.headers["etag"] == '"2"'
    r = revise(sworker, rpt["id"], 1, {"op": "set_field", "path": "/title", "value": "x"})
    assert (r.status_code, r.json()["code"]) == (412, "version_conflict")
    r = confirm(sworker, rpt["id"], None)
    assert (r.status_code, r.json()["code"]) == (428, "precondition_required")
    assert confirm(sworker, rpt["id"], 'W/"2"').status_code == 200  # weak tags compare by version


def test_idempotency_key_replays_and_rejects_reuse(sworker):
    _, rpt = stub_report(sworker, "hazard-pin")
    first = confirm(sworker, rpt["id"], 1, key="k-1")
    assert first.status_code == 200
    replay = confirm(sworker, rpt["id"], 1, key="k-1")  # stale If-Match, but it is the same request
    assert replay.status_code == 200 and replay.headers["idempotent-replayed"] == "true"
    assert replay.json()["version"] == 2
    r = confirm(sworker, rpt["id"], 2, action="cancel", key="k-1")
    assert (r.status_code, r.json()["code"]) == (422, "idempotency_key_reused")


def test_cancel_of_an_urgent_report_stays_visible_and_urgent(sworker, supervisor, superuser):
    sid, rpt = stub_report(sworker, "hazard-urgent")
    assert rpt["urgent"] and rpt["review_state"] == "machine_draft" and rpt["severity"] == "critical"
    r = confirm(sworker, rpt["id"], 1, "cancel", "screen")
    assert r.status_code == 200
    assert (r.json()["review_state"], r.json()["urgent"], r.json()["severity"]) == ("withdrawn", True, "critical")
    row = superuser.execute("SELECT worker_withdrew, urgent FROM app.report WHERE id = %s", (rpt["id"],)).fetchone()
    assert row == (True, True)
    seen = supervisor.client.get(f"/api/v1/sessions/{sid}/result", headers=supervisor.read)
    assert seen.status_code == 200 and seen.json()["reports"][0]["review_state"] == "withdrawn"
    r = confirm(sworker, rpt["id"], 2)
    assert (r.status_code, r.json()["code"]) == (409, "invalid_transition")


def test_location_wrong_then_move_pin_then_location_ok(sworker, superuser):
    _, rpt = stub_report(sworker, "candidates")
    r = confirm(sworker, rpt["id"], 1, "location_wrong")
    assert r.status_code == 200 and r.json()["review_state"] == "pending_review"
    assert superuser.execute("SELECT review_reason, location_review FROM app.report WHERE id = %s",
                             (rpt["id"],)).fetchone() == ("location_disputed", "disputed")
    pin = {"type": "Point", "coordinates": [-83.06215, 40.10342]}
    r = revise(sworker, rpt["id"], 2, {"op": "move_pin", "point": pin})
    assert r.status_code == 202, r.text
    assert superuser.execute("SELECT review_reason, location_review, body->'location'->>'verdict' FROM app.report "
                             "WHERE id = %s", (rpt["id"],)).fetchone() == (None, "user_set", "pin")
    r = confirm(sworker, rpt["id"], 3, "location_ok")
    assert r.status_code == 200 and r.json()["version"] == 4 and r.json()["location"]["point"] == pin
    assert confirm(sworker, rpt["id"], 4).json()["review_state"] == "confirmed"


def test_auto_accept_only_for_eligible_implicit_reports(sworker):
    _, rpt = stub_report(sworker, "implicit")
    r = confirm(sworker, rpt["id"], 1, channel="auto")
    assert r.status_code == 200 and r.json()["review_state"] == "auto_accepted"
    _, rpt = stub_report(sworker, "hazard-pin")
    r = confirm(sworker, rpt["id"], 1, channel="auto")
    assert (r.status_code, r.json()["code"]) == (409, "invalid_transition")


@pytest.mark.parametrize("name", ["answer", "answer-refused"])
def test_an_answer_is_never_confirmed(sworker, name):
    _, rpt = stub_report(sworker, name)
    assert rpt["review_policy"]["kind"] == "answer"
    for action in ("confirm", "location_ok", "location_wrong"):
        r = confirm(sworker, rpt["id"], 1, action)
        assert (r.status_code, r.json()["code"]) == (409, "invalid_transition"), action
    assert confirm(sworker, rpt["id"], 1, "cancel").json()["review_state"] == "withdrawn"


def test_confirmation_body_is_validated(sworker):
    _, rpt = stub_report(sworker, "hazard-pin")
    r = sworker.client.post(f"/api/v1/reports/{rpt['id']}/confirmations", headers={**sworker.read, "If-Match": '"1"'},
                            json={"action": "maybe", "channel": "voice"})
    assert (r.status_code, r.json()["code"]) == (422, "schema_invalid_fields")


# ---- revisions (R5) --------------------------------------------------------------------------

def test_revision_ops_bump_the_version_once(sworker):
    sid, rpt = stub_report(sworker, "corridor")
    r = revise(sworker, rpt["id"], 1,
               {"op": "set_field", "path": "/fields/asset_id", "value": "P-20931"},
               {"op": "set_field", "path": "/fields/details~1extra/crew", "value": "Line 4"},
               {"op": "set_field", "path": "/title", "value": "Pole leaning over US-30"},
               {"op": "fix_words", "transcript_id": "tr_corridor", "segment": 0, "from_word": 7, "to_word": 9,
                "text": "5 miles"},
               {"op": "change_type", "report_type": "utility.pole_lean"})
    assert r.status_code == 202, r.text
    conforms(r.json(), "RevisionAccepted")
    assert r.json()["version"] == 2 and r.json()["rerun"] == "extract" and r.headers["etag"] == '"2"'
    bundle = result(sworker, sid).json()
    BUNDLE.validate(bundle)
    rep = bundle["reports"][0]
    assert rep["version"] == 2 and rep["type"] == "utility.pole_lean@1.0.0" and rep["title"] == "Pole leaning over US-30"
    assert rep["fields"]["asset_id"] == "P-20931" and rep["fields"]["details/extra"] == {"crew": "Line 4"}
    seg = bundle["transcript"]["segments"][0]
    assert "about 5 miles back" in seg["text"] and "words" not in seg and bundle["transcript"]["kind"] == "human"


def test_set_field_on_a_slot_key_updates_the_read_back(sworker):
    _, rpt = stub_report(sworker, "ask-slot")
    r = revise(sworker, rpt["id"], 1, {"op": "set_field", "path": "/fields/asset_id", "value": "P-4417"})
    assert r.status_code == 202 and r.json()["rerun"] == "validate"
    rep = confirm(sworker, rpt["id"], 2).json()
    slot = next(s for s in rep["slots"] if s["key"] == "asset_id")
    assert (slot["display"], slot["confidence"]) == ("P-4417", 1.0)


@pytest.mark.parametrize("op", [
    {"op": "set_field", "path": "/severity", "value": "low"},
    {"op": "set_field", "path": "/fields", "value": {}},
    {"op": "set_field", "path": "/title", "value": 3},
    {"op": "fix_words", "transcript_id": "other", "segment": 0, "from_word": 0, "to_word": 1, "text": "x"},
    {"op": "fix_words", "transcript_id": "tr_corridor", "segment": 0, "from_word": 3, "to_word": 99, "text": "x"},
    {"op": "change_type", "report_type": "Not A Type"},
    {"op": "move_pin", "point": {"type": "Point", "coordinates": [200, 40]}},
    {"op": "teleport"},
])
def test_bad_ops_are_422_and_change_nothing(sworker, op):
    sid, rpt = stub_report(sworker, "corridor")
    r = revise(sworker, rpt["id"], 1, op)
    assert (r.status_code, r.json()["code"]) == (422, "schema_invalid_fields"), r.text
    assert result(sworker, sid).json()["reports"][0]["version"] == 1


def test_severity_is_raise_only_for_field_workers(sworker, supervisor):
    _, rpt = stub_report(sworker, "cloud")  # medium
    r = revise(sworker, rpt["id"], 1, {"op": "set_severity", "severity": "high"})
    assert r.status_code == 202 and r.json()["rerun"] is None
    r = revise(sworker, rpt["id"], 2, {"op": "set_severity", "severity": "low", "justification": "minor"})
    assert (r.status_code, r.json()["code"]) == (403, "forbidden")
    # all or nothing: a lowering op later in the request blocks the whole revision
    r = revise(sworker, rpt["id"], 2, {"op": "set_field", "path": "/title", "value": "x"},
               {"op": "set_severity", "severity": "info"})
    assert r.status_code == 403
    r = revise(supervisor, rpt["id"], 2, {"op": "set_severity", "severity": "low", "justification": "checked on site"})
    assert r.status_code == 202 and r.json()["version"] == 3
    assert confirm(sworker, rpt["id"], 3).json()["severity"] == "low"


def test_a_role_taken_away_in_keycloak_is_gone_on_the_next_call(sworker, supervisor, stub_client):
    _, rpt = stub_report(sworker, "cloud")  # medium
    # The supervisor's first call stores the supervisor role ...
    assert revise(supervisor, rpt["id"], 1, {"op": "set_severity", "severity": "high"}).status_code == 202
    # ... then Keycloak demotes them: the same user's next token carries field_worker only.
    demoted = Caller(stub_client)
    demoted.sub = supervisor.sub
    demoted.read = {"Authorization": f"Bearer {mint(supervisor.sub, 'A', 'openid read')}"}
    r = revise(demoted, rpt["id"], 2, {"op": "set_severity", "severity": "low", "justification": "x"})
    assert (r.status_code, r.json()["code"]) == (404, "not_found")  # another worker's report: not theirs to see


def test_revision_replay_returns_the_same_revision(sworker):
    _, rpt = stub_report(sworker, "implicit")
    op = {"op": "set_field", "path": "/fields/corner", "value": "NW"}
    first = revise(sworker, rpt["id"], 1, op, key="rev-1")
    again = revise(sworker, rpt["id"], 1, op, key="rev-1")
    assert again.status_code == 202 and again.json() == first.json() and again.headers["idempotent-replayed"] == "true"


# ---- who may act (09 R4/R5, 12 R9) -----------------------------------------------------------

def test_reports_are_isolated_by_org_and_by_worker(sworker, supervisor, stub_client):
    _, rpt = stub_report(sworker, "hazard-pin")
    other_org = Caller(stub_client, org="B", roles=("supervisor",))
    colleague = Caller(stub_client)
    for c in (other_org, colleague):
        assert confirm(c, rpt["id"], 1).status_code == 404
        assert revise(c, rpt["id"], 1, {"op": "set_field", "path": "/title", "value": "x"}).status_code == 404
    # a supervisor in the org sees it, may revise, but only the author confirms
    assert (r := confirm(supervisor, rpt["id"], 1)).status_code == 403 and r.json()["code"] == "forbidden"
    assert revise(supervisor, rpt["id"], 1, {"op": "set_field", "path": "/title", "value": "x"}).status_code == 202
    assert confirm(sworker, rpt["id"], 2).status_code == 200


def test_upload_token_cannot_confirm(sworker):
    _, rpt = stub_report(sworker, "hazard-pin")
    r = sworker.client.post(f"/api/v1/reports/{rpt['id']}/confirmations",
                            headers={**sworker.upload, "If-Match": '"1"'}, json={"action": "confirm", "channel": "voice"})
    assert (r.status_code, r.json()["code"]) == (403, "forbidden")


# ---- urgent placeholder (09 §4.7, 12 R7) -----------------------------------------------------

def put_fix(c: Caller, device: str, boot: int, mono_ns: int, acc_m: float):
    line = {"t_mono_ns": mono_ns, "boot": boot, "lat": 39.98861, "lon": -83.01734, "acc_m": acc_m,
            "provider": "fused", "tier": "raw"}
    body = (json.dumps(line) + "\n").encode()
    r = c.client.put(f"/api/v1/devices/{device}/trail/{ulid()}", content=body,
                     headers={**c.upload, "Repr-Digest": digest(body), "Content-Type": "application/x-ndjson"})
    assert r.status_code == 201, r.text


def test_urgent_hint_creates_an_unconfirmed_placeholder_at_once(worker):
    sid, _, r = open_session(worker, urgent=True)
    assert r.status_code == 201
    bundle = result(worker, sid).json()  # stub off: the pipeline hasn't run, the placeholder is there
    BUNDLE.validate(bundle)
    assert bundle["session"]["state"] == "receiving"
    [rep] = bundle["reports"]
    assert (rep["type"], rep["urgent"], rep["review_state"], rep["severity"]) == \
        ("generic.hazard@1.0.0", True, "machine_draft", "high")
    assert rep["location"]["verdict"] == "unresolved"  # no trail yet
    # a non-urgent session gets none
    sid2, _, _ = open_session(worker)
    assert result(worker, sid2).json()["reports"] == []


def test_an_urgent_upgrade_gets_one_placeholder(worker):
    """T3.6: the hint after the start creates the placeholder then; repeating the open adds none."""
    sid, body, _ = open_session(worker)
    assert result(worker, sid).json()["reports"] == []
    for _ in range(2):
        worker.client.put(f"/api/v1/sessions/{sid}", headers=worker.upload, json={**body, "urgent_hint": True})
    [rep] = result(worker, sid).json()["reports"]
    assert (rep["urgent"], rep["review_state"]) == (True, "machine_draft")


@pytest.mark.parametrize(("acc", "verdict"), [(6.0, "pin"), (80.0, "cloud")])
def test_placeholder_uses_the_latest_fix(worker, acc, verdict):
    device = worker.enrol()
    sid = ulid()
    body = open_body(sid, device, urgent=True, user_id=worker.sub)
    put_fix(worker, device, body["boot"], body["start"]["mono_ns"] - 5 * 10**9, acc)
    assert worker.client.put(f"/api/v1/sessions/{sid}", headers=worker.upload, json=body).status_code == 201
    [rep] = result(worker, sid).json()["reports"]
    loc = rep["location"]
    assert loc["verdict"] == verdict and loc["point"]["coordinates"] == [-83.01734, 39.98861]
    if verdict == "cloud":
        for region in ("region68", "region95"):
            ring = loc[region]["coordinates"][0]
            assert ring[0] == ring[-1] and len(ring) >= 4


def test_throttled_hint_still_gets_a_placeholder_without_notification(worker, superuser):
    device = worker.enrol()
    sids = [open_session(worker, device=device, urgent=True)[0] for _ in range(URGENT_LIMIT + 1)]
    rows = superuser.execute("SELECT s.urgent_throttled, r.notify FROM app.report r JOIN app.session s "
                             "ON s.org_id = r.org_id AND s.id = r.session_id WHERE r.session_id = ANY(%s) "
                             "ORDER BY s.created_at", (sids,)).fetchall()
    assert rows == [(False, True)] * URGENT_LIMIT + [(True, False)]


def test_stub_result_upgrades_the_placeholder_without_lowering_it(stub_client):
    w = Caller(stub_client)
    sid, _, _ = open_session(w, urgent=True)
    [rep] = result(w, sid, "corridor").json()["reports"]  # one report: the placeholder, upgraded in place
    assert rep["type"] == "utility.pole_damage@1.0.0" and rep["version"] == 2
    assert rep["urgent"] is True and rep["severity"] == "high"  # corridor says medium: never lowered
    assert rep["review_state"] == "pending_review"
