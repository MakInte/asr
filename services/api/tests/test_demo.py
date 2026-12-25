"""The demo's dry run (Rscribe plan T8.18, docs/demo/README.md): the drill scenario `drill-demo.json` played
through the real API, checking each step the presenter shows:

    record → verify → feed → recommend → message → link → hotspot

Speech recognition is scripted with the scenario's words, except one call the "phone" mishears and its scouter
corrects. Retrieval uses the fake models of test_protocols (HashEmbedder, PickCiter); the real models' figures
are in evals/protocols. Jobs are called directly, as the worker would. All data synthetic.
"""

from __future__ import annotations

import asyncio
import json
from pathlib import Path

import jsonschema
import psycopg

from fieldvoice_api import embed, jobqueue, protocols
from fieldvoice_api.db import Database
from fieldvoice_api.pipeline import jobs
from fieldvoice_api.pipeline.stt import ScriptedEngine

from .conftest import SCHEMAS, Caller
from .test_drill import dclient, fresh_org, suggest_for_new_faults, user_id  # noqa: F401  (fixture)
from .test_embed import HashEmbedder
from .test_pipeline import audio, finished_session, run_pipeline
from .test_protocols import PickCiter
from .test_protocols import run as run_with_models
from .test_scouterstate import Clock, put

DEMO = json.loads((SCHEMAS / "examples" / "drill-demo.json").read_text())
GUIDE = (Path(__file__).resolve().parents[3] / "docs" / "demo" / "storm-safety-guide.md").read_text()

#: The call the phone mishears in the dry run: the scouter fixes one word on the check screen.
MISHEARD = {"maple-out": ("No power on the whole block on Maple, about fourteen customers out.",
                          {"segment": 0, "from_word": 9, "to_word": 10, "text": "forty"})}


def drive(pg, store, *steps, engine=None):
    """Runs job coroutines in order with the worker's resources bound (as test_verification.run)."""
    async def go():
        db = Database(pg["app"])
        await db.open()
        jobqueue.bind(jobqueue.Resources(db, store, None, stt=engine, extractor=None))
        try:
            for s in steps:
                await s()
        finally:
            jobqueue.bind(None)
            await db.close()
    asyncio.run(go())


def load_guide(client, pg, store, org, boss: Caller, embedder) -> str:
    """The demo guide uploaded by the supervisor, indexed and embedded."""
    g = client.post("/api/v1/guides", headers=boss.read, json={"title": "Storm patrol safety", "work_functions": []})
    assert g.status_code == 201, g.text
    gid = g.json()["id"]
    r = client.put(f"/api/v1/guides/{gid}/file", content=GUIDE.encode(),
                   headers={**boss.read, "Content-Type": "text/markdown"})
    assert r.status_code == 201, r.text
    run_with_models(pg, store, lambda: protocols.index_guide(org_id=str(org), guide_id=gid, version=1))
    with psycopg.connect(pg["super"]) as su:
        chunks = [c for (c,) in su.execute("SELECT id FROM app.guide_chunk WHERE guide_id = %s", (gid,)).fetchall()]
    assert chunks
    for cid in chunks:
        run_with_models(pg, store, lambda cid=cid: embed.embed(org_id=str(org), kind="guide_chunk", owner_id=cid),
                        embedder=embedder)
    return gid


def report_of(client, c: Caller, sid: str) -> dict:
    (rep,) = client.get(f"/api/v1/sessions/{sid}/result", headers=c.read).json()["reports"]
    return client.get(f"/api/v1/reports/{rep['id']}", headers=c.read).json()["report"]


def flag_of(pg, report_id: str) -> str | None:
    with psycopg.connect(pg["super"]) as su:
        row = su.execute("SELECT id FROM app.hazard_flag WHERE report_id = %s", (report_id,)).fetchone()
    return row[0] if row else None


def test_the_demo_scenario_is_a_valid_drill():
    schema = json.loads((SCHEMAS / "drill-scenario.schema.json").read_text())
    jsonschema.Draft202012Validator(schema).validate(DEMO)
    assert DEMO["synthetic"] is True


def test_the_demo_runs_end_to_end(dclient, pg, store):
    client = dclient
    org = fresh_org(pg, "DEMO")
    boss = Caller(client, org="DEMO", roles=("supervisor",))
    disp = Caller(client, org="DEMO", roles=("dispatcher",))
    parts = sorted({m for crew in DEMO["crews"] for m in crew["members"]})
    players = {part: Caller(client, org="DEMO") for part in parts}
    cast = {part: user_id(pg, c) for part, c in players.items()}
    embedder = HashEmbedder()
    gid = load_guide(client, pg, store, org, boss, embedder)

    r = client.post("/api/v1/drills", headers=boss.read, json={"scenario": DEMO, "cast": cast})
    assert r.status_code == 201, r.text
    drill = r.json()
    assert drill["calls"] == 10 and drill["storm_status"] == "active"
    script = client.get(f"/api/v1/drills/{drill['id']}/script", headers=players["east-1"].read).json()
    assert [s["call_id"] for s in script["steps"]] == ["maple-wire", "fifth-fire", "oak-fire"]

    # ---- record, verify: each call through the real pipeline; one transcript is corrected ----
    clock, phones = Clock(), {part: c.enrol() for part, c in players.items()}
    reports: dict[str, dict] = {}
    for call in sorted(DEMO["calls"], key=lambda c: (c["at_s"], c["id"])):
        c = players[call["part"]]
        sid = finished_session(c, audio(), where=tuple(call["point"]))
        if call["id"] in MISHEARD:
            heard, fix = MISHEARD[call["id"]]
            drive(pg, store, lambda sid=sid: jobs.transcribe(org_id=str(org), session_id=sid),
                  engine=ScriptedEngine(heard))
            t = client.get(f"/api/v1/sessions/{sid}/transcript", headers=c.read).json()
            assert t["verification"]["status"] == "awaiting"            # waits for the scouter's check
            assert "fourteen" in t["transcript"]["segments"][0]["text"]
            r = client.post(f"/api/v1/sessions/{sid}/submit", headers=c.read,
                            json={"verified_text": call["say"], "word_edits": [fix], "photo_ids": []})
            assert r.status_code == 202, r.text
            assert r.json()["verification"]["mode"] == "scouter"
            drive(pg, store, lambda sid=sid: jobs.extract(org_id=str(org), session_id=sid))
        else:
            run_pipeline(pg, store, org, sid, ScriptedEngine(call["say"]))
        reports[call["id"]] = report_of(client, c, sid)
        for part, p in players.items():
            assert put(p, phones[part], "available", clock()).status_code == 200
        suggest_for_new_faults(pg, store, org)
        run_with_models(pg, store, lambda rid=reports[call["id"]]["id"]: protocols.report_refs(
            org_id=str(org), report_id=rid), embedder=embedder, citer=PickCiter("35 feet"))

    out = reports["maple-out"]
    assert out["fields"]["customers_out"] == 40                  # the corrected word, not "fourteen"
    assert out["transcript_verification"] == "verified"

    # ---- feed: the dispatcher's live feed has the reports, the check and the suggestions ----
    items = client.get("/api/v1/feed", headers=disp.read, params={"limit": 200}).json()["items"]
    kinds = {i["type"] for i in items}
    assert {"report_submitted", "transcript_verified", "dispatch_suggested"} <= kinds, kinds
    checked = [i for i in items if i["type"] == "transcript_verified" and i["body"]["edits"] == 1]
    assert len(checked) == 1

    # ---- recommend: the wire down on Maple has a ranked suggestion, its finder first ----
    wire = reports["maple-wire"]
    fid = flag_of(pg, wire["id"])
    assert fid
    suggested = next(i for i in items if i["type"] == "dispatch_suggested" and i["refs"]["flag_id"] == fid)
    rec = client.get(f"/api/v1/recommendations/{suggested['refs']['recommendation_id']}", headers=disp.read)
    assert rec.status_code == 200, rec.text
    ranked = [x["user_id"] for x in rec.json()["body"]["candidates"]]
    assert ranked[0] == cast["east-1"]

    # ---- message: the dispatcher sends the top suggestion a spoken message; the phone gets it ----
    m = client.post("/api/v1/messages", headers=disp.read, json={
        "to_user_ids": [ranked[0]], "text": "Stay with the wire on Maple and keep people 35 feet back.",
        "priority": "urgent", "refs": {"flag_id": fid},
        "source_recommendation_id": suggested["refs"]["recommendation_id"]})
    assert m.status_code == 201, m.text
    east1 = players["east-1"]
    inbox = client.get(f"/api/v1/devices/{phones['east-1']}/messages", headers=east1.read).json()["messages"]
    assert [x["id"] for x in inbox] == [m.json()["id"]]
    r = client.post(f"/api/v1/messages/{m.json()['id']}/receipts", headers=east1.read,
                    json={"device_id": phones["east-1"], "spoken_at": inbox[0]["created_at"]})
    assert r.status_code in (200, 201), r.text
    again = client.get(f"/api/v1/recommendations/{suggested['refs']['recommendation_id']}", headers=disp.read).json()
    assert again["message_ids"] == [m.json()["id"]]

    # ---- link: the report cites the guide; nearby wires down are suggested as one fault ----
    refs = client.get(f"/api/v1/reports/{wire['id']}/protocols", headers=east1.read)
    assert refs.status_code == 200, refs.text
    (ref,) = refs.json()["refs"]
    assert ref["guide_id"] == gid and ref["section"].endswith("2.1 Downed conductors")
    assert GUIDE[ref["offset"]:ref["offset"] + ref["length"]] == ref["quote"]
    church = flag_of(pg, reports["church-wire"]["id"])
    links = client.get(f"/api/v1/hazard-flags/{church}/links", headers=disp.read).json()["links"]
    dup = [x for x in links if x["kind"] == "duplicate" and x["state"] == "suggested"]
    assert dup, links
    r = client.post(f"/api/v1/fault-links/{dup[0]['id']}/confirm", headers=disp.read)
    assert r.status_code == 200 and r.json()["state"] == "confirmed", r.text

    # ---- hotspot: the drill's faults cluster at Maple and Fifth; the lone ones far off are not hot ----
    h = client.get("/api/v1/analysis/hotspots", headers=disp.read, params={"storm": drill["storm_event_id"]}).json()
    assert h["faults"] >= 7

    def cell_at(lon: float, lat: float) -> dict:
        def inside(f):
            ring = f["geometry"]["coordinates"][0]
            xs, ys = [q[0] for q in ring], [q[1] for q in ring]
            return min(xs) <= lon < max(xs) and min(ys) <= lat < max(ys)
        return next(f["properties"] for f in h["features"] if inside(f))

    cluster = [c["point"] for c in DEMO["calls"] if c["id"] in ("maple-wire", "fifth-fire", "school-wire",
                                                                 "alley-line", "maple-tree")]
    assert all(cell_at(*pt)["class"] == "hot" for pt in cluster)
    assert sum(f["properties"]["count"] for f in h["features"] if f["properties"]["class"] == "hot") >= 5
    far = [c["point"] for c in DEMO["calls"] if c["id"] in ("oak-fire", "county-wire")]
    assert all(cell_at(*pt)["class"] == "ns" for pt in far)

    # ---- the drill's own result: every call as the scenario expects ----
    res = client.get(f"/api/v1/drills/{drill['id']}/result", headers=boss.read).json()
    assert res["totals"]["calls"] == res["totals"]["ok"] == 10 and res["totals"]["extra_sessions"] == 0, res["totals"]
    assert all(all(c["checks"].values()) for c in res["calls"]), [c for c in res["calls"]
                                                                   if not all(c["checks"].values())]
