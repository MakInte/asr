"""Storm drill mode (plan 6.8, X10): the bundled synthetic scenario is set up, each part's phone gets its own
script, the calls go through the real pipeline (speech recognition scripted with the scenario's words), and
the result is the same on two dry runs. Drill faults stay out of real exports. All data synthetic."""

from __future__ import annotations

import json
import uuid

import psycopg
import pytest
from fastapi.testclient import TestClient

from fieldvoice_api import admin, recommend
from fieldvoice_api.auth import StaticKeySource
from fieldvoice_api.main import create_app
from fieldvoice_api.pipeline.stt import ScriptedEngine

from .conftest import ORG_CLAIMS, SCHEMAS, Caller, jwks, make_settings
from .test_anchoring import run_jobs
from .test_breakglass import err
from .test_scouterstate import Clock, put
from .test_pipeline import audio, finished_session, run_pipeline

SCENARIO = json.loads((SCHEMAS / "examples" / "drill-scenario.json").read_text())


def fresh_org(pg, key: str) -> uuid.UUID:
    slug = f"org-drill-{uuid.uuid4().hex[:8]}"
    ORG_CLAIMS[key] = {slug: {"id": f"kc-{slug}"}}
    org = admin.seed_org(slug, f"Drill {key}", f"kc-{slug}", url=pg["migrate"])
    admin.require_dpop(slug, False, url=pg["migrate"])
    return uuid.UUID(org)


@pytest.fixture(scope="module")
def dclient(pg, store, pushes):
    app = create_app(make_settings(pg, pipeline=True), store=store, keys=StaticKeySource(jwks()), push=pushes)
    with TestClient(app) as c:
        yield c
    for k in [k for k in ORG_CLAIMS if k.startswith("DR")]:
        del ORG_CLAIMS[k]


def user_id(pg, c: Caller) -> str:
    c.client.get("/api/v1/config", headers=c.read)      # the user row is made on first use
    with psycopg.connect(pg["super"]) as su:
        return str(su.execute("SELECT id FROM app.app_user WHERE kc_sub = %s", (c.sub,)).fetchone()[0])


def suggest_for_new_faults(pg, store, org) -> None:
    """Runs fv:recommend for each of the org's faults that has no suggestion yet and asked for one."""
    with psycopg.connect(pg["super"]) as su:
        todo = [r[0] for r in su.execute(
            """SELECT args->>'flag_id' FROM jobs.procrastinate_jobs j WHERE task_name = 'fv:recommend'
               AND args->>'org_id' = %s AND NOT EXISTS (SELECT 1 FROM app.recommendation r
                                                         WHERE r.subject_id = j.args->>'flag_id')""",
            (str(org),)).fetchall()]
    for fid in todo:
        run_jobs(pg, store, make_settings(pg), (recommend.recommend, {"org_id": str(org), "flag_id": fid}))


def dry_run(client, pg, store, key: str) -> dict:
    """One full dry run in an org of its own: the drill's result."""
    org = fresh_org(pg, key)
    boss = Caller(client, org=key, roles=("supervisor",))
    players = {part: Caller(client, org=key) for part in ("north-1", "north-2", "south-1")}
    cast = {part: user_id(pg, c) for part, c in players.items()}
    r = client.post("/api/v1/drills", headers=boss.read, json={"scenario": SCENARIO, "cast": cast})
    assert r.status_code == 201, r.text
    drill = r.json()
    assert drill["calls"] == 5 and drill["storm_status"] == "active"
    storm = client.get(f"/api/v1/storm-events/{drill['storm_event_id']}", headers=boss.read).json()
    assert storm["exercise"] is True and storm["name"].startswith("DRILL: ")

    steps = []
    for part, c in players.items():
        s = client.get(f"/api/v1/drills/{drill['id']}/script", headers=c.read).json()
        assert s["parts"] == [part] and s["exercise"] is True and {x["part"] for x in s["steps"]} == {part}
        steps += [(x["at_s"], x["call_id"], c, x) for x in s["steps"]]
    everything = client.get(f"/api/v1/drills/{drill['id']}/script", headers=boss.read).json()
    assert len(everything["steps"]) == 5

    # Every phone is on shift: a heartbeat after each call places each scouter at their latest report (D1
    # off), then the T7.19 job makes its suggestions for the call's fault, as the worker would right away.
    clock, phones = Clock(), {part: c.enrol() for part, c in players.items()}
    for _, _, c, step in sorted(steps, key=lambda t: (t[0], t[1])):
        sid = finished_session(c, audio(), where=tuple(step["point"]))
        run_pipeline(pg, store, org, sid, ScriptedEngine(step["say"]))
        for part, p in players.items():
            assert put(p, phones[part], "available", clock()).status_code == 200
        suggest_for_new_faults(pg, store, org)

    r = client.get(f"/api/v1/drills/{drill['id']}/result", headers=boss.read)
    assert r.status_code == 200, r.text
    assert err(client.get(f"/api/v1/drills/{drill['id']}/result", headers=players["north-1"].read)) == (
        403, "forbidden")
    return {"drill": drill, "result": r.json(), "boss": boss, "players": players}


def test_two_dry_runs_of_the_scenario_give_the_same_result(dclient, pg, store):
    one, two = dry_run(dclient, pg, store, "DR1"), dry_run(dclient, pg, store, "DR2")
    a, b = one["result"], two["result"]
    assert a["totals"] == {"calls": 5, "played": 5, "reports": 5, "faults": 2, "ok": 5, "extra_sessions": 0}, a
    assert all(c["checks"] and all(c["checks"].values()) for c in a["calls"]), a["calls"]
    wire = next(c for c in a["calls"] if c["call_id"] == "n1-wire")
    assert wire["got"]["fault_in_drill"] is True and wire["got"]["fault_hazard"] == "wire_down"
    # T7.19: the engine's suggestions are part of the result. The wire down: only its finder has a place yet
    # (the others rank after, as places unknown); north-2 patrols the zone it lies in.
    assert wire["got"]["candidates"][0] == "north-1" and sorted(wire["got"]["candidates"]) == [
        "north-1", "north-2", "south-1"]
    assert wire["got"]["notify"] == ["north-2"] and wire["checks"]["candidates"] and wire["checks"]["notify"]
    fire = next(c for c in a["calls"] if c["call_id"] == "n1-fire")
    assert fire["got"]["candidates"] == ["north-1", "north-2", "south-1"] and fire["got"]["notify"] == ["north-2"]
    assert a["scenario_sha256"] == b["scenario_sha256"] == one["drill"]["scenario_sha256"]
    assert {k: v for k, v in a.items() if k != "drill_id"} == {k: v for k, v in b.items() if k != "drill_id"}
    assert a["result_sha256"] == b["result_sha256"]

    # Drill faults are exercise data: real exports leave them out; naming the drill's storm shows them.
    boss = one["boss"]
    real = dclient.get("/api/v1/exports/faults?format=geojson", headers=boss.read)
    assert real.status_code == 200, real.text
    assert real.json()["features"] == []
    drill = dclient.get(f"/api/v1/exports/faults?format=geojson&storm_event_id={one['drill']['storm_event_id']}",
                        headers=boss.read)
    assert len(drill.json()["features"]) == 2


def test_drill_checks(dclient, pg):
    fresh_org(pg, "DR3")
    boss, worker = Caller(dclient, org="DR3", roles=("supervisor",)), Caller(dclient, org="DR3")
    players = {part: Caller(dclient, org="DR3") for part in ("north-1", "north-2", "south-1")}
    cast = {part: user_id(pg, c) for part, c in players.items()}
    post = lambda who, body: dclient.post("/api/v1/drills", headers=who.read, json=body)  # noqa: E731
    assert err(post(worker, {"scenario": SCENARIO, "cast": cast})) == (403, "forbidden")
    assert err(post(boss, {"scenario": SCENARIO, "cast": {**cast, "extra": cast["north-1"]}})) == (
        422, "cast_mismatch")
    same = {part: cast["north-1"] for part in cast}
    assert err(post(boss, {"scenario": SCENARIO, "cast": same})) == (422, "cast_mismatch")
    bad = {**SCENARIO, "zones": [{**SCENARIO["zones"][0], "crew": "nobody"}]}
    assert post(boss, {"scenario": bad, "cast": cast}).status_code == 422

    # Someone on a real storm's crew can't be cast: the drill would take them off it.
    storm = dclient.post("/api/v1/storm-events", headers=boss.read, json={"name": "Real storm"}).json()
    crew = dclient.post("/api/v1/crews", headers=boss.read, json={"name": "Real crew",
                                                                 "storm_event_id": storm["id"]}).json()
    r = dclient.put(f"/api/v1/crews/{crew['id']}/members/{cast['south-1']}", headers=boss.read, json={})
    assert r.status_code == 200, r.text
    r = post(boss, {"scenario": SCENARIO, "cast": cast})
    assert err(r) == (409, "in_real_crew") and "south-1" in r.json()["detail"]
    assert err(dclient.get("/api/v1/drills/drl_" + "0" * 20, headers=boss.read)) == (404, "not_found")


def test_a_real_fault_never_joins_a_drill_storm(dclient, pg):
    """With a drill the org's only active storm, a fault filed by someone outside its crews joins no storm."""
    fresh_org(pg, "DR4")
    boss = Caller(dclient, org="DR4", roles=("supervisor",))
    players = {part: Caller(dclient, org="DR4") for part in ("north-1", "north-2", "south-1")}
    cast = {part: user_id(pg, c) for part, c in players.items()}
    assert dclient.post("/api/v1/drills", headers=boss.read, json={"scenario": SCENARIO,
                                                                   "cast": cast}).status_code == 201
    other = Caller(dclient, org="DR4")
    r = dclient.post("/api/v1/hazard-flags", headers=other.read, json={
        "hazard_type": "flooding", "severity": "low", "point": {"type": "Point", "coordinates": [-89.6, 39.8]},
        "confirm_new": True})
    assert r.status_code == 201, r.text
    with psycopg.connect(pg["super"]) as su:
        assert su.execute("SELECT storm_event_id FROM app.hazard_flag WHERE id = %s",
                          (r.json()["id"],)).fetchone() == (None,)
