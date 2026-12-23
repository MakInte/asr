"""Dispatch recommendations (Rscribe plan T7.19; recommend.py, migration 0043).

The arithmetic first: the ranking against a golden file (hand-worked numbers checked below it), who should
hear about a report, the template note and the model-draft guard. Then the endpoints and the proactive job on
an org of their own (org-r) with `live_positions` on, so scouters stand where the tests put them. There is no
routing service in the tests: every drive is the straight-line estimate (routing.Router, T7.18).

Regenerate the golden file after a deliberate change with FV_UPDATE_GOLDEN=1, and check the diff by hand.
All synthetic.
"""

from __future__ import annotations

import asyncio
import json
import os
import uuid
from datetime import UTC, datetime, timedelta
from pathlib import Path

import pytest

from fieldvoice_api import admin, jobqueue, recommend, routing
from fieldvoice_api.db import Database

from .conftest import ORG_CLAIMS, Caller, make_settings, set_tenant
from .test_reports import conforms, stub_report
from .test_scouterstate import Clock, put, uid_of

GOLDEN = Path(__file__).parent / "fixtures" / "recommend"
NOW = datetime(2026, 12, 23, 18, 0, tzinfo=UTC)
# Somewhere quiet: [lon, lat]. A degree of latitude is ~111 km; 0.01° ~1.1 km.
LON, LAT = -100.0, 45.0


# ---- the arithmetic ------------------------------------------------------------------------------------


def _rank_from(raw: dict) -> list[dict]:
    fault = recommend.Fault(**raw["fault"])
    legs = {u: routing.Leg(**leg) for u, leg in raw["legs"].items()}
    starts = {u: datetime.fromisoformat(v) for u, v in raw["shift_starts"].items()}
    return recommend.rank(fault, raw["scouters"], legs, skills=raw["skills"], function_names=raw["function_names"],
                          loads=raw["loads"], shift_starts=starts, shift_length_h=raw["shift_length_h"],
                          now=datetime.fromisoformat(raw["now"]), limit=raw["limit"])


def test_the_ranking_matches_the_golden_file():
    got = _rank_from(json.loads((GOLDEN / "rank_input.json").read_text()))
    path = GOLDEN / "rank_expected.json"
    if os.environ.get("FV_UPDATE_GOLDEN"):
        path.write_text(json.dumps(got, indent=1, sort_keys=True) + "\n")
    assert got == json.loads(path.read_text())


def test_the_golden_ranking_is_the_hand_worked_one():
    got = _rank_from(json.loads((GOLDEN / "rank_input.json").read_text()))
    by = {c["display_name"]: c for c in got}
    # Off shift, en route and unavailable scouters are never candidates.
    assert set(by) == {"Ana", "Ben", "Cy", "Dee", "Eli"}
    assert [c["display_name"] for c in got] == ["Ana", "Dee", "Ben", "Cy", "Eli"]
    # Ana: 6 min by road, qualified, free, 2 h into 12.
    assert by["Ana"]["score"] == 6.0 and by["Ana"]["qualified"] is True
    assert by["Ana"]["reasons"] == ["6 min drive (2.5 mi)", "qualified: Line patrol", "on shift 2 h of 12 h"]
    # Dee: 4 min, but finishing a report (+5) and one open work order on her crew (+10).
    assert by["Dee"]["score_parts"] == {"drive": 4.0, "state": 5, "load": 10}
    # Ben: 10 min estimate, not qualified for a wire down (+20).
    assert by["Ben"]["score_parts"] == {"drive": 10.0, "skill": 20}
    assert by["Ben"]["reasons"][0] == "about 10 min drive (4.3 mi)" and by["Ben"]["approximate"] is True
    # Cy: 3 min, but on a job (+30) and with 30 min of shift left (+15).
    assert by["Cy"]["score_parts"] == {"drive": 3.0, "state": 30, "shift": 15}
    assert "shift nearly over" in by["Cy"]["reasons"]
    # Eli: no place (as 60 min) and a stale phone (+15).
    assert by["Eli"]["score_parts"] == {"drive": 60, "stale": 15} and by["Eli"]["eta_s"] is None
    assert by["Eli"]["reasons"][0] == "place unknown"


def test_the_skill_match_counts_only_when_the_org_has_said():
    skills = {"line": ["wire_down", "pole_down"], "tree": ["tree_on_line"], "lead": ["*"], "patrol": []}
    assert recommend.qualified(["line"], "wire_down", skills) == (True, "line")
    assert recommend.qualified(["patrol"], "wire_down", skills) == (False, "")
    assert recommend.qualified(["lead"], "fire", skills) == (True, "lead")         # * covers every hazard
    assert recommend.qualified(["patrol"], "fire", {"patrol": [], "line": []}) == (None, "")
    assert recommend.qualified([], "outage", {}) == (None, "")


def scouter(uid: str, name: str, state: str, lon: float | None, lat: float | None, crews=(), source="live",
            fix_at=None, stale=False) -> dict:
    return {"user_id": uid, "display_name": name, "state": state, "crews": list(crews), "work_functions": [],
            "position": None if lon is None else {"lon": lon, "lat": lat}, "stale": stale,
            "position_source": source if lon is not None else "none", "last_fix_at": fix_at}


def test_who_hears_about_a_report():
    report = {"lon": LON, "lat": LAT, "user_id": "author"}
    crew = {"id": "crw_1", "name": "North", "lead": False}
    people = [
        scouter("author", "Author", "available", LON, LAT),                     # made it
        scouter("near", "Near", "available", LON, LAT + 0.01),                  # ~0.7 mi north
        scouter("far", "Far", "available", LON, LAT + 0.1),                     # ~6.9 mi
        scouter("zone", "Zone", "available", LON, LAT + 0.1, crews=[crew]),     # far, but patrols its zone
        scouter("job", "Job", "en_route", None, None),                          # heading to a job near it
        scouter("off", "Off", "off_shift", LON, LAT),                           # not on shift
        scouter("away", "Away", "unavailable", LON, LAT),
    ]
    got = recommend.recipients(report, people, zones={"crw_1": ["Zone 7"]}, jobs={"job": 900.0},
                               radius_m=2 * recommend.MI)
    assert [r["user_id"] for r in got] == ["near", "zone", "job"]
    assert got[0]["reasons"] == ["0.7 mi north of it"]
    assert got[1]["reasons"] == ["patrols Zone 7"]
    assert got[2]["reasons"] == ["heading to a job 0.6 mi from it"] and got[2]["distance_m"] is None
    # A wider radius takes in the far one.
    wide = recommend.recipients(report, people, zones={}, jobs={}, radius_m=10 * recommend.MI)
    assert [r["user_id"] for r in wide] == ["near", "far", "zone"]


def test_the_template_note_says_what_where_and_what_to_watch():
    report = {"lon": LON, "lat": LAT, "asset_id": "P-1042", "notes_for_others": None}
    near = scouter("near", "Near", "available", LON, LAT + 0.01)
    assert recommend.template_note(report, "wire_down", near) == (
        "Wire down reported 0.7 mi south of you at P-1042. Treat it as energized and keep 35 ft back.")
    nowhere = scouter("x", "X", "available", None, None)
    assert recommend.template_note({**report, "asset_id": None, "notes_for_others": "Elm Rd is shut"}, None,
                                   nowhere) == "A report reported near your area. Scouter says: Elm Rd is shut"
    assert len(recommend.template_note({**report, "notes_for_others": "x" * 900}, "fire", near)) <= recommend.NOTE_MAX


def test_a_model_draft_may_not_bring_new_numbers():
    facts = "Wire down 0.7 mi south of you at P-1042"
    assert recommend.grounded("Wire down 0.7 mi south at P-1042. Keep back.", facts)
    assert not recommend.grounded("Wire down 3 mi south at P-1042.", facts)
    assert not recommend.grounded("Wire down at P-1043.", facts)


def test_the_drafter_keeps_good_model_notes_and_falls_back_otherwise(monkeypatch):
    d = recommend.Drafter("http://127.0.0.1:9", "m")
    drafts = [{"user_id": "a", "reasons": ["0.7 mi north of it"], "text": "Wire down reported 0.7 mi south of you."},
              {"user_id": "b", "reasons": ["patrols Zone 7"], "text": "Wire down reported near your area."}]
    monkeypatch.setattr(d, "_call", lambda facts: {"a": "Wire down 0.7 mi south of you; keep back.",
                                                   "b": "Wire down 12 mi away."})
    got = asyncio.run(d.rewrite({"asset_id": None}, "wire_down", drafts))
    assert got == {"a": "Wire down 0.7 mi south of you; keep back."}       # b added a number: template stays

    def down(facts):
        raise OSError("refused")
    monkeypatch.setattr(d, "_call", down)
    assert asyncio.run(d.rewrite({}, "wire_down", drafts)) == {}


def test_the_feed_headline():
    c = [{"display_name": "Ana", "eta_s": 360}, {"display_name": "Ben", "eta_s": 600}]
    assert recommend.headline("wire_down", c) == "2 scouters could take this wire down: Ana 6 min, Ben 10 min"
    assert recommend.headline("fire", []) == "No scouter is free to take this fire"


# ---- the endpoints ---------------------------------------------------------------------------------------


@pytest.fixture(scope="module")
def org_r(pg):
    """An org of its own with live positions on, so the scouters stand where the tests put them."""
    slug = f"org-r-{uuid.uuid4().hex[:8]}"
    ORG_CLAIMS["REC"] = {slug: {"id": f"kc-{slug}"}}
    org = admin.seed_org(slug, "Org R", f"kc-{slug}", url=pg["migrate"])
    admin.require_dpop(slug, False, url=pg["migrate"])
    set_tenant(slug, pg["migrate"], {"live_positions": True})
    yield {"id": org, "slug": slug}
    del ORG_CLAIMS["REC"]


def at_place(c: Caller, state: str, lon: float, lat: float, clock: Clock) -> tuple[str, str]:
    device = c.enrol()
    r = put(c, device, state, clock(), position={"lon": lon, "lat": lat, "acc_m": 8.0})
    assert r.status_code == 200, r.text
    return device, r.json()["position_source"]


def flag(c: Caller, lon: float, lat: float, hazard: str = "wire_down", severity: str = "critical") -> dict:
    r = c.client.post("/api/v1/hazard-flags", headers=c.read,
                      json={"hazard_type": hazard, "severity": severity, "confirm_new": True,
                            "point": {"type": "Point", "coordinates": [lon, lat]}})
    assert r.status_code == 201, r.text
    return r.json()


def cands(c: Caller, fid: str, **params):
    return c.client.get(f"/api/v1/hazard-flags/{fid}/candidates", headers=c.read, params=params)


def run_job(pg, store, settings, flag_id: str, org) -> None:
    async def go():
        db = Database(pg["app"])
        await db.open()
        jobqueue.bind(jobqueue.Resources(db, store, settings))
        try:
            await recommend.recommend(org_id=str(org), flag_id=flag_id)
        finally:
            jobqueue.bind(None)
            await db.close()

    asyncio.run(go())


SPOTS = iter(range(1, 1000))


@pytest.fixture
def scene(client, org_r, superuser):
    """Four scouters around a spot of the test's own (a degree of longitude apart, ~79 km): near and free,
    far and free, near and on a job, and off shift."""
    lon, lat = LON + next(SPOTS), LAT
    clock = Clock()
    people = {}
    for name, state, dlat in (("near", "available", 0.005), ("far", "available", 0.2), ("busy", "on_job", 0.01),
                              ("home", "off_shift", 0.0)):
        c = Caller(client, org="REC")
        device, source = at_place(c, state, lon, lat + dlat, clock)
        people[name] = {"caller": c, "uid": uid_of(superuser, device), "device": device, "source": source}
    return {"lon": lon, "lat": lat, "people": people}


def test_only_dispatch_roles_get_recommendations(client, org_r, scene):
    boss = Caller(client, org="REC", roles=("supervisor",))
    fid = flag(boss, scene["lon"], scene["lat"])["id"]
    assert cands(Caller(client, org="REC"), fid).status_code == 403
    assert cands(Caller(client, org="REC", roles=("auditor",)), fid).status_code == 403
    for role in ("dispatcher", "supervisor", "admin"):
        r = cands(Caller(client, org="REC", roles=(role,)), fid)
        assert r.status_code == 200, (role, r.text)
        conforms(r.json(), "FaultCandidates")


def test_candidates_rank_free_and_near_first(client, org_r, scene, superuser):
    disp = Caller(client, org="REC", roles=("dispatcher",))
    p = scene["people"]
    assert p["near"]["source"] == "live"
    fid = flag(disp, scene["lon"], scene["lat"])["id"]
    body = cands(disp, fid, limit=50).json()
    mine = [c["user_id"] for c in body["candidates"] if c["user_id"] in {x["uid"] for x in p.values()}]
    # Near and free, then near but on a job (+30), then 22 km away (~46 min estimated); never the one off shift.
    assert mine == [p["near"]["uid"], p["busy"]["uid"], p["far"]["uid"]]
    near = body["candidates"][0]
    assert near["approximate"] is True and near["eta_s"] < 120 and near["reasons"][0].startswith("about 1 min drive")
    assert body["routing"] == "estimate" and body["hazard_type"] == "wire_down"
    # It was kept, and reads back with the messages sent from it.
    rid = body["recommendation_id"]
    assert rid.startswith("rec_")
    msg = disp.client.post("/api/v1/messages", headers=disp.read,
                           json={"to_user_ids": [p["near"]["uid"]], "text": "Can you take the wire down?",
                                 "refs": {"flag_id": fid}, "source_recommendation_id": rid})
    assert msg.status_code == 201, msg.text
    back = disp.client.get(f"/api/v1/recommendations/{rid}", headers=disp.read)
    assert back.status_code == 200, back.text
    conforms(back.json(), "Recommendation")
    assert back.json()["message_ids"] == [msg.json()["id"]] and back.json()["kind"] == "candidates"
    assert back.json()["body"]["candidates"][0]["user_id"] == p["near"]["uid"]


def test_the_skill_mapping_moves_the_unqualified_down(client, org_r, scene, pg, superuser):
    disp = Caller(client, org="REC", roles=("dispatcher",))
    p = scene["people"]
    admin.add_work_function(org_r["slug"], "line", "Line patrol", url=pg["migrate"])
    admin.set_work_function_hazards(org_r["slug"], "line", ["wire_down"], url=pg["migrate"])
    superuser.execute("INSERT INTO app.user_access (org_id, user_id, work_functions) VALUES (%s, %s, '{line}') "
                      "ON CONFLICT (org_id, user_id) DO UPDATE SET work_functions = '{line}'",
                      (org_r["id"], p["far"]["uid"]))
    try:
        fid = flag(disp, scene["lon"], scene["lat"])["id"]
        by = {c["user_id"]: c for c in cands(disp, fid, limit=50).json()["candidates"]}
        assert by[p["far"]["uid"]]["qualified"] is True and "qualified: Line patrol" in by[p["far"]["uid"]]["reasons"]
        assert by[p["near"]["uid"]]["qualified"] is False and by[p["near"]["uid"]]["score_parts"]["skill"] == 20
        # A tree on a line: the org hasn't said who is qualified, so nobody gains or loses.
        tid = flag(disp, scene["lon"], scene["lat"], hazard="tree_on_line", severity="high")["id"]
        assert {c["qualified"] for c in cands(disp, tid, limit=50).json()["candidates"]} == {None}
    finally:
        admin.set_work_function_hazards(org_r["slug"], "line", [], url=pg["migrate"])


def test_closed_and_unknown_faults(client, org_r, scene, superuser):
    disp = Caller(client, org="REC", roles=("dispatcher",))
    fid = flag(disp, scene["lon"], scene["lat"])["id"]
    superuser.execute("UPDATE app.hazard_flag SET status = 'cancelled' WHERE id = %s", (fid,))
    r = cands(disp, fid)
    assert (r.status_code, r.json()["code"]) == (409, "fault_closed")
    assert cands(disp, "flt_" + "0" * 32).status_code == 404
    assert cands(disp, "nope").status_code in (400, 422)
    assert cands(disp, fid, limit=0).status_code in (400, 422)


def test_notify_suggestions_name_who_is_near_with_a_draft(stub_client, client, org_r, scene, superuser):
    disp = Caller(client, org="REC", roles=("dispatcher",))
    author = Caller(stub_client, org="REC")
    _, rpt = stub_report(author, "hazard-pin")
    superuser.execute(
        """UPDATE app.report SET body = jsonb_set(jsonb_set(body, '{location}', %s::jsonb),
                  '{fields}', coalesce(body->'fields', '{}') || '{"hazard": "wire_down", "asset_id": "P-77"}'::jsonb)
           WHERE id = %s""",
        (json.dumps({"point": {"type": "Point", "coordinates": [scene["lon"], scene["lat"]]}}), rpt["id"]))
    r = disp.client.post(f"/api/v1/reports/{rpt['id']}/notify-suggestions", headers=disp.read)
    assert r.status_code == 200, r.text
    body = r.json()
    conforms(body, "NotifySuggestions")
    p = scene["people"]
    who = [x["user_id"] for x in body["recipients"]]
    # A wire down widens the radius to 5 mi: near and busy, not far (14 mi) and not the one off shift.
    assert p["near"]["uid"] in who and p["busy"]["uid"] in who
    assert p["far"]["uid"] not in who and p["home"]["uid"] not in who
    near = next(x for x in body["recipients"] if x["user_id"] == p["near"]["uid"])
    assert near["drafted_by"] == "template" and near["text"].startswith("Wire down reported 0.3 mi south of you at P-77.")
    assert body["radius_m"] == round(5 * recommend.MI) and body["message"]["priority"] == "urgent"
    assert body["message"]["refs"]["report_id"] == rpt["id"]
    # 409 without a place; 403 for a worker.
    superuser.execute("UPDATE app.report SET body = body - 'location' WHERE id = %s", (rpt["id"],))
    r = disp.client.post(f"/api/v1/reports/{rpt['id']}/notify-suggestions", headers=disp.read)
    assert (r.status_code, r.json()["code"]) == (409, "no_location")
    assert author.client.post(f"/api/v1/reports/{rpt['id']}/notify-suggestions",
                              headers=author.read).status_code == 403


def test_a_safety_fault_gets_a_suggestion_in_the_feed(client, org_r, scene, superuser, pg, store):
    disp = Caller(client, org="REC", roles=("dispatcher",))
    f = flag(disp, scene["lon"], scene["lat"])
    jobs = superuser.execute("SELECT count(*) FROM jobs.procrastinate_jobs WHERE task_name = 'fv:recommend' "
                             "AND args->>'flag_id' = %s", (f["id"],)).fetchone()[0]
    assert jobs == 1
    low = flag(disp, scene["lon"], scene["lat"], hazard="leaning_pole", severity="medium")
    assert superuser.execute("SELECT count(*) FROM jobs.procrastinate_jobs WHERE task_name = 'fv:recommend' "
                             "AND args->>'flag_id' = %s", (low["id"],)).fetchone()[0] == 0
    run_job(pg, store, make_settings(pg), f["id"], org_r["id"])
    items = disp.client.get("/api/v1/feed", headers=disp.read, params={"types": "dispatch_suggested"}).json()["items"]
    item = next(i for i in items if i["refs"]["flag_id"] == f["id"])
    assert item["headline"].startswith("3 scouters could take this wire down: ")
    assert item["severity"] == "critical" and item["links"]["recommendation"].startswith("/api/v1/recommendations/rec_")
    assert len(item["body"]["candidates"]) == 3 and item["body"]["notify_recommendation_id"] is None
    # Nothing was sent.
    assert superuser.execute("SELECT count(*) FROM app.dispatch_message WHERE ref_flag_id = %s",
                             (f["id"],)).fetchone()[0] == 0
