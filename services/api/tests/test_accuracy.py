"""The accuracy loop (plan 2.4): corrections, WER, the weekly report and the boost list it feeds back into
speech recognition. Sessions run through the pipeline of test_pipeline (org-p, scripted speech)."""

from __future__ import annotations

import asyncio
import time
import uuid

import pytest

from fieldvoice_api import accuracy_api, jobqueue
from fieldvoice_api.db import Database
from fieldvoice_api.pipeline.accuracy import align, misses, wer, wer_written, words, written
from fieldvoice_api.pipeline.stt import ScriptedEngine

from .conftest import Caller
from .test_pipeline import audio, finished_session, org_p, pclient, run_pipeline  # noqa: F401  (fixtures)

RUN = uuid.uuid4().hex[:6]
HEARD = "pole p one zero zero one is leaning we need two cross arms"
SAID = "pole p one zero zero one is leaning we need two crossarms"


def test_wer_counts_word_edits_against_the_reference():
    assert words("Pole P-1001, leaning!") == ["pole", "p", "1001", "leaning"]
    assert wer("pole down on circuit eleven", "pole town on circuit eleven") == (1, 5)
    assert wer(SAID, HEARD) == (2, 12)   # crossarms → cross (sub) + arms (ins)
    assert [op for op, *_ in align(["a", "b"], ["a"])] == ["ok", "del"]
    assert [op for op, *_ in align(["a"], ["x", "a"])] == ["ins", "ok"]
    assert wer("", "noise") == (1, 0)


def test_written_form_scores_what_was_heard_not_how_numbers_are_written():
    """T7.4: Parakeet and Whisper write "P-1001" where the reference says "p one zero zero one"."""
    assert written("transformer t x four oh four about thirty five customers") == \
        ["transformer", "tx404", "about", "35", "customers"]
    assert written("Transformer TX-404, about 35 customers") == ["transformer", "tx404", "about", "35", "customers"]
    assert written("pole p one zero zero one") == written("Pole P-1,001") == ["pole", "p1001"]
    assert written("need two crossarms and add 3") == ["need", "2", "crossarms", "and", "add", "3"]
    assert wer_written("switch s w seven is de energized", "Switch SW7 is de-energized.") == (0, 5)
    assert wer_written("span four oh two", "span 42") == (1, 2)   # a dropped digit is still an error
    assert wer("span four oh two", "span 402") == (3, 4)          # the spoken-form gate is unchanged


def test_misses_are_content_words_not_numbers_or_filler():
    assert misses(SAID, HEARD) == {"crossarms": 1}
    assert misses("pole one two three is down", "pole one too tree is town") == {"down": 1}


def processed(c: Caller, pg, store, org, heard: str, engine_name: str) -> str:
    sid = finished_session(c, audio())
    run_pipeline(pg, store, org, sid, ScriptedEngine(heard, engine_name))
    return sid


def test_corrections_by_the_worker_or_a_manager_only(pclient, pg, store, org_p):  # noqa: F811
    worker = Caller(pclient, org="P")
    sid = processed(worker, pg, store, org_p, HEARD, f"scripted-{RUN}")
    put = lambda c, text: c.client.put(f"/api/v1/sessions/{sid}/transcript-correction", headers=c.read,  # noqa: E731
                                       json={"text": text})
    r = put(worker, SAID)
    assert r.status_code == 200, r.text
    assert (r.json()["errors"], r.json()["ref_words"], r.json()["machine"]) == (2, 12, HEARD)
    assert put(Caller(pclient, org="P"), "something else").status_code == 404   # RLS: workers see only their own
    assert put(Caller(pclient, org="P", roles=("auditor",)), SAID).status_code == 403
    assert put(Caller(pclient, org="A"), SAID).status_code == 404   # another org's session doesn't exist
    sup = Caller(pclient, org="P", roles=("supervisor",))
    r = put(sup, SAID + " now")
    assert r.status_code == 200 and (r.json()["errors"], r.json()["ref_words"]) == (2, 13)
    got = worker.client.get(f"/api/v1/sessions/{sid}/transcript-correction", headers=worker.read).json()
    assert got["corrected"] == SAID + " now"

    fresh = finished_session(worker, audio())   # queued, not transcribed yet
    r = worker.client.put(f"/api/v1/sessions/{fresh}/transcript-correction", headers=worker.read, json={"text": "x"})
    assert (r.status_code, r.json()["code"]) == (409, "not_transcribed")


def test_the_report_measures_wer_and_corrections_feed_the_boost_list(pclient, pg, store, org_p):  # noqa: F811
    worker = Caller(pclient, org="P")
    engine = f"scripted-{RUN}-b"
    for _ in range(2):
        sid = processed(worker, pg, store, org_p, HEARD, engine)
        assert worker.client.put(f"/api/v1/sessions/{sid}/transcript-correction", headers=worker.read,
                                 json={"text": SAID}).status_code == 200
    admin_ = Caller(pclient, org="P", roles=("admin",))
    assert pclient.post("/api/v1/accuracy/reports", headers=worker.read, json={}).status_code == 403
    r = pclient.post("/api/v1/accuracy/reports", headers=admin_.read, json={"days": 7})
    assert r.status_code == 200, r.text
    (rep,) = [x for x in r.json()["reports"] if x["engine"] == engine]
    assert (rep["sessions"], rep["ref_words"], rep["errors"]) == (2, 24, 4) and rep["wer"] == pytest.approx(4 / 24)
    assert rep["top_misses"] == [{"word": "crossarms", "count": 2}]
    assert "crossarms" in r.json()["boost_terms"]

    sup = Caller(pclient, org="P", roles=("supervisor",))
    listed = pclient.get("/api/v1/accuracy/reports", headers=sup.read, params={"engine": engine}).json()["reports"]
    assert [x["id"] for x in listed] == [rep["id"]]
    assert pclient.get("/api/v1/accuracy/reports", headers=worker.read).status_code == 403

    # The next session is transcribed listening for what workers had to correct.
    eng = ScriptedEngine(SAID, engine)
    run_pipeline(pg, store, org_p, finished_session(worker, audio()), eng)
    assert eng.calls[0][0] == "crossarms" or "crossarms" in eng.calls[0][:200]


def test_admins_keep_manual_boost_terms_across_refreshes(pclient):
    admin_ = Caller(pclient, org="P", roles=("admin",))
    term = f"Recloser {RUN}"
    r = pclient.put(f"/api/v1/setup/boost-terms/{term}", headers=admin_.read, json={"weight": 50})
    assert r.status_code == 200 and r.json()["term"] == term.lower() and r.json()["source"] == "manual"
    assert pclient.put(f"/api/v1/setup/boost-terms/{term}", headers=Caller(pclient, org="P").read,
                       json={}).status_code == 403
    pclient.post("/api/v1/accuracy/reports", headers=admin_.read, json={})
    terms = pclient.get("/api/v1/setup/boost-terms", headers=Caller(pclient, org="P").read).json()["terms"]
    assert {"term": term.lower(), "weight": 50, "source": "manual"}.items() <= next(
        t for t in terms if t["term"] == term.lower()).items()
    assert pclient.delete(f"/api/v1/setup/boost-terms/{term}", headers=admin_.read).status_code == 204
    assert pclient.delete(f"/api/v1/setup/boost-terms/{term}", headers=admin_.read).status_code == 404


def test_the_weekly_job_reports_every_org(pclient, pg, store, org_p, superuser):  # noqa: F811
    ts = int(time.time()) + 3600   # an hour on: no other run used this key

    async def go():
        db = Database(pg["app"])
        await db.open()
        jobqueue.bind(jobqueue.Resources(db, store))
        try:
            await accuracy_api.accuracy_weekly(timestamp=ts)
            await accuracy_api.accuracy_report(org_id=str(org_p), end=ts)
        finally:
            jobqueue.bind(None)
            await db.close()

    asyncio.run(go())
    queued = superuser.execute("SELECT args->>'org_id' FROM jobs.procrastinate_jobs WHERE task_name = "
                               "'fv:accuracy_report' AND (args->>'end')::bigint = %s", (ts,)).fetchall()
    orgs = {r[0] for r in queued}
    assert str(org_p) in orgs and pg["orgs"]["A"] in orgs
    (n,) = superuser.execute("SELECT count(*) FROM app.accuracy_report WHERE org_id = %s AND period_end = to_timestamp(%s)",
                             (org_p, ts)).fetchone()
    assert n >= 1
    superuser.execute("DELETE FROM jobs.procrastinate_jobs WHERE task_name = 'fv:accuracy_report' "
                      "AND (args->>'end')::bigint = %s", (ts,))


def test_the_ci_gate_fails_a_regression_of_more_than_one_point(tmp_path):
    import json
    import subprocess
    import sys
    from pathlib import Path

    root = Path(__file__).resolve().parents[3]
    gate = root / "tools" / "wer-gate.py"
    base = json.loads((root / "evals" / "stt" / "baseline.json").read_text())
    key = "wer_written" if base.get("wer_written") is not None else "wer"
    for delta, engine, code in ((0.009, base["engine"], 0), (0.011, base["engine"], 1), (-0.05, "other", 1)):
        (tmp_path / "r.json").write_text(json.dumps({**base, key: base[key] + delta, "engine": engine}))
        r = subprocess.run([sys.executable, str(gate), "--result", str(tmp_path / "r.json")], capture_output=True, text=True)
        assert r.returncode == code, (delta, engine, r.stderr)
    assert subprocess.run([sys.executable, str(gate)], capture_output=True).returncode == 0   # the committed result


def test_another_engines_output_is_scored_on_the_same_set(tmp_path):
    """T7.4: whisper.cpp runs outside the API; its hypotheses are scored like an in-process engine's."""
    import json
    from pathlib import Path

    from fieldvoice_api.pipeline.evalset import main

    root = Path(__file__).resolve().parents[3] / "evals" / "stt"
    hyp = tmp_path / "hyp.jsonl"
    hyp.write_text(json.dumps({"id": "01", "text": "Pole P-1001 is leaning toward the road. We need two crossarms.",
                               "decode_s": 0.5}) + "\n")
    out = tmp_path / "r.json"
    assert main(["--hypotheses", str(hyp), "--engine", "whisper.cpp:test", "--set", str(root / "set.jsonl"),
                 "--out", str(out)]) == 0
    r = json.loads(out.read_text())
    first = r["per_clip"][0]
    assert (first["errors_written"], first["errors"]) == (0, 4)   # "p one zero zero one" vs "p 1001"
    assert r["per_clip"][1]["hypothesis"] == "" and r["engine"] == "whisper.cpp:test" and r["clips"] == 10
    assert r["wer_written"] < r["wer"] <= 1.0
