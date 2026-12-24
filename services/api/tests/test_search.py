"""`GET /search` (search.py): the ranking and the snippets without a database, then the endpoint over an org of
its own. The embedding model is test_embed's `HashEmbedder`. All synthetic."""

from __future__ import annotations

import asyncio
import json
import uuid

import psycopg
import pytest

from fieldvoice_api import admin, embed, retention
from fieldvoice_api.search import fuse, marks, snippet

from .conftest import ORG_CLAIMS, Caller
from .test_api import conforms as api_conforms
from .test_api import open_session
from .test_embed import HashEmbedder, worker  # noqa: F401 (a fixture)


def test_a_number_comes_first_and_two_ways_of_matching_beat_one():
    got = fuse({"number": ["n"], "asset": [], "words": ["a", "b", "c"], "meaning": ["c", "d"]})
    assert got == [("n", ["number"]), ("c", ["words", "meaning"]), ("a", ["words"]), ("b", ["words"]), ("d", ["meaning"])]
    assert fuse({"words": ["a", "b", "a"]}) == [("a", ["words"]), ("b", ["words"])], "folded: its best place counts"


def test_marks_take_an_id_whole_and_leave_lone_letters():
    text = "P is for pole P-1043, not P-1044"
    assert [text[a:b] for a, b in marks(text, {"p", "1043"})] == ["P", "1043"]
    assert marks(text, {"p"}) == []


def test_a_snippet_shows_the_words_around_the_hits():
    long = "nothing here " * 40 + "the gate key is at the farm office " + "and more " * 40
    parts = snippet(long, {"gate", "key"})
    assert [p["text"] for p in parts if p["hit"]] == ["gate", "key"]
    text = "".join(p["text"] for p in parts)
    assert text.startswith("…") and text.endswith("…") and len(text) < 190 and "  " not in text
    assert snippet("Short  text", set()) == [{"text": "Short text", "hit": False}]
    assert snippet("", {"x"}) == []
    assert snippet("x" * 500, set())[0]["text"] == "x" * 180, "one word longer than a snippet"


@pytest.fixture(scope="module")
def world(client, pg):
    slug = f"org-sea-{uuid.uuid4().hex[:8]}"
    ORG_CLAIMS["SEA"] = {slug: {"id": f"kc-{slug}"}}
    org = admin.seed_org(slug, "Org S", f"kc-{slug}", url=pg["migrate"])
    admin.require_dpop(slug, False, url=pg["migrate"])
    boss, hand = Caller(client, org="SEA", roles=("supervisor",)), Caller(client, org="SEA")
    for c in (boss, hand):
        assert client.get("/api/v1/config", headers=c.read).status_code == 200
    ids = {u["display_name"]: u["id"] for u in client.get("/api/v1/users", headers=boss.read).json()["users"]}
    yield {"org": org, "boss": boss, "hand": hand, "ids": ids}
    del ORG_CLAIMS["SEA"]


@pytest.fixture
def report(world, superuser):
    """Puts a report in the org, with its session and transcript. The words of each test are its own."""
    def make(text, title="Report", summary=None, by="boss", checked=None, **fields) -> str:
        sid, _, r = open_session(world[by])
        assert r.status_code == 201, r.text
        who = world["ids"][world[by].sub]
        superuser.execute("INSERT INTO app.session_transcript (org_id, session_id, engine, body, text, audio_ms) "
                          "VALUES (%s, %s, 'test', '{}', %s, 1000)", (world["org"], sid, text))
        body = {"title": title, "fields": {"summary": summary, **fields}}
        return superuser.execute(
            "INSERT INTO app.report (org_id, session_id, user_id, report_type, severity, review_state, body) VALUES "
            "(%s, %s, %s, 'utility.hazard', 'high', 'pending_review', %s) RETURNING id",
            (world["org"], sid, who, json.dumps(body))).fetchone()[0]
    return make


@pytest.fixture
def fault(client, world, superuser):
    def make(note=None, hazard="tree_on_line", **set_) -> str:
        r = client.post("/api/v1/hazard-flags", headers=world["boss"].read, json={
            "hazard_type": hazard, "severity": "high", "confirm_new": True, "note": note,
            "point": {"type": "Point", "coordinates": [-87.0, 41.0]}})
        assert r.status_code == 201, r.text
        for k, v in set_.items():
            superuser.execute(f"UPDATE app.hazard_flag SET {k} = %s WHERE id = %s", (v, r.json()["id"]))
        return r.json()["id"]
    return make


@pytest.fixture
def model(client):
    client.app.state.search_embedder = HashEmbedder()
    yield client.app.state.search_embedder
    del client.app.state.search_embedder


def find(client, who, q, **params):
    r = client.get("/api/v1/search", headers=who.read, params={"q": q, **params})
    assert r.status_code == 200, r.text
    for i in r.json()["items"]:
        api_conforms(i, "SearchItem")
    return r.json()


def ids(out) -> list[str]:
    return [i["id"] for i in out["items"]]


def test_words_are_found_in_any_form_in_each_text(client, world, report, fault, superuser):
    a = report("The recloser quit humming by the quarry", summary="Recloser trouble")
    b = report("nothing", title="Quarries flooded")
    c = fault("Behind the quarry gate")
    d = fault("x")
    superuser.execute("INSERT INTO app.hazard_flag_revision (org_id, flag_id, version, to_status, actor, note, request_sha256) "
                      "VALUES (%s, %s, 2, 'reported', %s, 'Crew parked at the quarry', %s)",
                      (world["org"], d, world["ids"][world["boss"].sub], b"\0" * 32))
    out = find(client, world["boss"], "quarry")
    assert set(ids(out)) == {a, b, c, d} and out["count"] == 4 and out["meaning"] is False
    by = {i["id"]: i for i in out["items"]}
    assert {i: by[i]["where"] for i in (a, b, c, d)} == {a: "transcript", b: "report", c: "note", d: "history"}
    assert [p["text"] for p in by[b]["snippet"] if p["hit"]] == ["Quarries"]
    assert (by[a]["kind"], by[a]["state"], by[a]["report_id"]) == ("report", "pending_review", a)
    assert (by[c]["kind"], by[c]["state"], by[c]["hazard_type"], by[c]["report_id"]) == ("fault", "reported", "tree_on_line", None)
    assert ids(find(client, world["boss"], '"quarry gate"')) == [c]
    assert ids(find(client, world["boss"], "quarry -gate -recloser", kind="fault")) == [d]
    assert find(client, world["boss"], "quarry", limit=1)["count"] == 4


def test_an_id_is_found_however_it_was_written(client, world, report):
    a, b = report("Pole P-70431 is leaning"), report("no id said", asset_id="P70431")
    for q in ("P-70431", "p70431", "P 70431", "70431", "pole 70431"):
        assert a in ids(find(client, world["boss"], q)), q
    assert set(ids(find(client, world["boss"], "P-70431"))) == {a, b}
    assert find(client, world["boss"], "P-7043")["items"] == []


def test_a_short_name_finds_its_record_first(client, world, report, fault):
    r, f = report("said"), fault(None)
    for name, rid in ((f"RPT-{r[-4:].upper()}", r), (f"flt {f[-6:]}", f), (f, f)):
        got = find(client, world["boss"], name)["items"]
        assert got and got[0]["id"] == rid and got[0]["matched"] == ["number"], name


def test_a_feeder_finds_the_faults_on_everything_it_feeds(client, world, fault, superuser):
    def asset(kind, name, parent=None):
        return superuser.execute(
            "INSERT INTO app.asset (org_id, source, external_id, asset_type, name, parent_id) VALUES "
            "(%s, 'gis', %s, %s, %s, %s) RETURNING id", (world["org"], uuid.uuid4().hex, kind, name, parent)).fetchone()[0]
    feeder = asset("feeder", "CKT-88B")
    f = fault("x", asset_id=asset("pole", "P-88001", asset("lateral", "L-1", feeder)))
    fault("x", asset_id=asset("pole", "P-88002"))
    [i] = find(client, world["boss"], "ckt 88b")["items"]
    assert (i["id"], i["matched"], i["asset"]) == (f, ["asset"], "CKT-88B")


def test_a_report_is_listed_as_the_fault_it_filed(client, world, report, fault):
    r = report("A walnut fell on the span")
    f = fault("Tree across", report_id=r)
    [i] = find(client, world["boss"], "walnut")["items"]
    assert (i["kind"], i["id"], i["report_id"], i["where"]) == ("fault", f, r, "transcript")
    [i] = find(client, world["boss"], "walnut", kind="report")["items"]
    assert (i["kind"], i["id"]) == ("report", r)


def test_the_scouters_checked_words_replace_the_machines(client, world, report, superuser):
    r = report("the sycamour is down")
    sid = superuser.execute("SELECT session_id FROM app.report WHERE id = %s", (r,)).fetchone()[0]
    who = world["ids"][world["boss"].sub]
    superuser.execute("INSERT INTO app.session_verification (org_id, session_id, user_id, mode, verified_text, verified_body, "
                      "submitted_at, submitted_by, request_sha256) VALUES (%s, %s, %s, 'urgent_after', "
                      "'the sycamore is down', '{}', now(), %s, %s)", (world["org"], sid, who, who, b"\0" * 32))
    assert ids(find(client, world["boss"], "sycamore")) == [r]
    assert ids(find(client, world["boss"], "sycamour")) == []


def test_a_storm_narrows_both_kinds(client, world, report, fault, superuser):
    before = report("zucchini farm")
    superuser.execute("UPDATE app.report SET created_at = now() - interval '2 days' WHERE id = %s", (before,))
    storm = client.post("/api/v1/storm-events", headers=world["boss"].read, json={"name": "S"}).json()["id"]
    now, on = report("zucchini farm"), fault("zucchini farm", storm_event_id=storm)
    off = fault("zucchini farm", storm_event_id=None)
    assert set(ids(find(client, world["boss"], "zucchini"))) == {before, now, on, off}
    assert set(ids(find(client, world["boss"], "zucchini", storm_event_id=storm))) == {now, on}


def test_meaning_finds_what_the_words_do_not_and_goes_with_its_transcript(
        client, world, report, superuser, pg, model, worker, monkeypatch):  # noqa: F811
    r = report("porcupine cable vault smoke underground")
    sid = superuser.execute("SELECT session_id FROM app.report WHERE id = %s", (r,)).fetchone()[0]
    worker(lambda db: embed.embed(org_id=str(world["org"]), kind="transcript", owner_id=sid))
    # Six words of the query in the text of five: similar, but not every word is there.
    monkeypatch.setitem(embed.TASKS, "search", "vault")
    out = find(client, world["boss"], "porcupine cable smoke underground tunnel")
    assert out["meaning"] is True
    [i] = out["items"]
    assert (i["id"], i["matched"], i["where"]) == (r, ["meaning"], "transcript")
    assert find(client, world["boss"], "giraffe")["items"] == [], "below the floor"
    other = Caller(client, org="B", roles=("supervisor",))
    assert find(client, other, "porcupine cable smoke underground tunnel")["items"] == []

    superuser.execute("UPDATE app.session_transcript SET created_at = now() - interval '9 days' WHERE session_id = %s", (sid,))

    async def delete(db):
        async with db.tx(world["org"]) as conn:
            return await retention.run_type(conn, None, world["org"], "transcript", 7)
    worker(delete)
    assert superuser.execute("SELECT count(*) FROM app.text_embedding WHERE owner_id = %s", (sid,)).fetchone()[0] == 0
    assert find(client, world["boss"], "porcupine")["items"] == []


def test_a_model_that_is_down_leaves_the_words_even_only_some(client, world, report):
    class Down:
        model = "down"

        async def embed(self, texts):
            raise embed.EmbedderUnavailable("no")
    r = report("marmalade on the insulator")
    client.app.state.search_embedder = Down()
    try:
        out = find(client, world["boss"], "marmalade tangerine")
    finally:
        del client.app.state.search_embedder
    assert out["meaning"] is False and ids(out) == [r] and out["items"][0]["matched"] == ["some_words"]


def test_people_find_only_what_they_may_see(client, world, report):
    mine, theirs = report("cobblestone lane", by="hand"), report("cobblestone lane")
    assert ids(find(client, world["hand"], "cobblestone")) == [mine]
    assert set(ids(find(client, world["boss"], "cobblestone"))) == {mine, theirs}
    assert find(client, Caller(client, org="B", roles=("supervisor",)), "cobblestone")["items"] == []


def test_odd_queries_are_answered(client, world):
    for q in ("the", "((", '""', "--", "a & b | !c", "it's", "%s", "é漢"):
        find(client, world["boss"], q)
    assert client.get("/api/v1/search", headers=world["boss"].read, params={"q": " \0 "}).status_code == 422
    assert client.get("/api/v1/search", headers=world["boss"].read, params={"q": "x"}).status_code == 400
