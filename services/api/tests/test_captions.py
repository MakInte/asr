"""Photo captions (Rscribe plan T7.28; captions.py): the org setting, the `fv:caption` job, what shows the caption
(the photo, the feed, search) and what doesn't change (severity). In an org of its own (org_s), so turning
`photo_captions` on touches no other test.

The vision model is faked: `FakeCaptioner` answers a fixed caption and keeps the bytes it was given, so the test
can check the photo reached it decrypted. The real model's behaviour is measured in evals/captions.
"""

from __future__ import annotations

import asyncio
import json
import threading
import uuid
from datetime import UTC, datetime, timedelta
from http.server import BaseHTTPRequestHandler, HTTPServer

import pytest

from fieldvoice_api import captions, jobqueue, retention
from fieldvoice_api.db import Database
from fieldvoice_api.pipeline.schema_subset import validate

from .conftest import Caller, jpeg, photo_put, set_tenant
from .test_reports import conforms
from .test_scouterstate import org_s  # noqa: F401  (fixture)

PNG = b"\x89PNG\r\n\x1a\n" + bytes(32)
ANSWER = {"caption": "  A wooden pole snapped  at the base, with a  primary wire on the road. ",
          "equipment": ["pole", "conductor", "pole"], "damage": ["none_visible", "broken_pole", "wire_down"]}


class FakeCaptioner:
    model = "fake-vl"

    def __init__(self, answer: dict | None = None) -> None:
        self.answer, self.seen = answer or ANSWER, []

    async def caption(self, data: bytes, content_type: str) -> dict:
        self.seen.append((data, content_type))
        return captions.tidy(self.answer)


# ---- no database ------------------------------------------------------------------------------------


def test_tidy_cleans_the_answer():
    c = captions.tidy(ANSWER)
    assert c == {"text": "A wooden pole snapped at the base, with a primary wire on the road.",
                 "equipment": ["pole", "conductor"], "damage": ["broken_pole", "wire_down"]}
    assert captions.tidy({"caption": "x", "equipment": [], "damage": []})["damage"] == ["none_visible"]
    long = captions.tidy({"caption": "word " * 60, "equipment": ["meter"], "damage": ["none_visible"]})
    assert len(long["text"]) <= captions.CAPTION_MAX + 1 and long["text"].endswith("word…")
    assert captions.search_text(c) == ("A wooden pole snapped at the base, with a primary wire on the road. "
                                       "pole conductor broken pole wire down")


def test_the_schema_holds_the_model_to_the_tag_lists():
    assert validate(captions.SCHEMA, {"caption": "A pole.", "equipment": ["pole"], "damage": ["none_visible"]}) == []
    assert validate(captions.SCHEMA, {"caption": "A pole.", "equipment": ["dragon"], "damage": ["none_visible"]})
    assert validate(captions.SCHEMA, {"caption": "A pole.", "equipment": [], "damage": []})
    assert validate(captions.SCHEMA, {"caption": "", "equipment": [], "damage": ["none_visible"]})


class _Fake(BaseHTTPRequestHandler):
    seen: list[dict] = []
    status, reply = 200, {}

    def do_POST(self):  # noqa: N802
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        _Fake.seen.append({"path": self.path, **body})
        out = json.dumps(_Fake.reply).encode()
        self.send_response(_Fake.status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(out)))
        self.end_headers()
        self.wfile.write(out)

    def log_message(self, *a):
        pass


def test_llm_captioner_sends_the_image_inline_and_tells_a_refusal_from_an_outage():
    srv = HTTPServer(("127.0.0.1", 0), _Fake)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    try:
        cap = captions.LlmCaptioner(f"http://127.0.0.1:{srv.server_port}/v1/", "qwen3-vl-30b-a3b-q4_k_m")
        _Fake.status, _Fake.reply = 200, {"choices": [{"message": {"content": json.dumps(ANSWER)}}]}
        out = asyncio.run(cap.caption(b"\xff\xd8 image \xff\xd9", "image/jpeg"))
        assert out["damage"] == ["broken_pole", "wire_down"]
        sent = _Fake.seen[-1]
        assert sent["path"] == "/v1/chat/completions" and sent["model"] == "qwen3-vl-30b-a3b-q4_k_m"
        assert sent["response_format"]["json_schema"]["schema"] == captions.SCHEMA
        image = sent["messages"][1]["content"][0]["image_url"]["url"]
        assert image == "data:image/jpeg;base64,/9ggaW1hZ2Ug/9k="

        _Fake.reply = {"choices": [{"message": {"content": json.dumps({"caption": "x"})}}]}
        with pytest.raises(captions.CaptionerUnavailable, match="schema"):
            asyncio.run(cap.caption(b"x", "image/png"))
        # What llama.cpp (build 13368) answers without --mmproj:
        _Fake.status, _Fake.reply = 500, {"error": {"code": 500, "type": "server_error", "message":
                                                   "image input is not supported - hint: if this is unexpected, "
                                                   "you may need to provide the mmproj"}}
        with pytest.raises(captions.CaptionerRefused):
            asyncio.run(cap.caption(b"x", "image/png"))
        _Fake.status, _Fake.reply = 503, {"error": {"message": "Loading model"}}
        with pytest.raises(captions.CaptionerUnavailable):
            asyncio.run(cap.caption(b"x", "image/png"))
    finally:
        srv.shutdown()
    with pytest.raises(captions.CaptionerUnavailable):
        asyncio.run(captions.LlmCaptioner(f"http://127.0.0.1:{srv.server_port}/v1", "m", timeout_s=1)
                    .caption(b"x", "image/png"))


# ---- the job and the reads ----------------------------------------------------------------------------


def run_job(pg, client, org_id, photo_id: str, captioner=None) -> None:
    async def go():
        db = Database(pg["app"])
        await db.open()
        jobqueue.bind(jobqueue.Resources(db, client.app.state.store, client.app.state.settings, captioner=captioner))
        try:
            await captions.caption(org_id=str(org_id), photo_id=photo_id)
        finally:
            jobqueue.bind(None)
            await db.close()
    asyncio.run(go())


def queued(superuser, photo_id: str) -> int:
    return superuser.execute("SELECT count(*) FROM jobs.procrastinate_jobs WHERE task_name = 'fv:caption' "
                             "AND args->>'photo_id' = %s AND status = 'todo'", (photo_id,)).fetchone()[0]


@pytest.fixture
def scene(client, org_s):  # noqa: F811
    """A scouter in org_s with a device and a high-severity fault to put photos on."""
    c = Caller(client, org="S")
    device = c.enrol()
    r = client.post("/api/v1/hazard-flags", headers=c.read, json={
        "hazard_type": "flooding", "severity": "low", "point": {"type": "Point", "coordinates": [-100.5, 35.5]},
        "confirm_new": True})
    assert r.status_code == 201, r.text
    return {"c": c, "device": device, "flag": r.json(), "org": org_s}


def test_off_by_default_no_job_and_no_caption(client, pg, superuser, scene):
    r = photo_put(scene["c"], scene["device"], flag_id=scene["flag"]["id"], where=(-100.5, 35.5))
    assert r.status_code == 201, r.text
    assert r.json()["caption"] is None and queued(superuser, r.json()["id"]) == 0
    fake = FakeCaptioner()
    run_job(pg, client, scene["org"]["id"], r.json()["id"], fake)    # queued before the org turned it off
    assert fake.seen == []


def test_a_photo_is_captioned_shown_marked_machine_made_and_searchable(client, pg, superuser, scene):
    set_tenant(scene["org"]["slug"], pg["migrate"], {"photo_captions": True})
    c, flag = scene["c"], scene["flag"]
    data = jpeg()
    r = photo_put(c, scene["device"], data, flag_id=flag["id"], where=(-100.5, 35.5))
    assert r.status_code == 201, r.text
    pid = r.json()["id"]
    assert queued(superuser, pid) == 1
    drawing = photo_put(c, scene["device"], PNG, flag_id=flag["id"], where=(-100.5, 35.5), layer="drawing",
                        drawing_of=pid, content_type="image/png")
    assert drawing.status_code == 201, drawing.text
    assert queued(superuser, drawing.json()["id"]) == 0                       # a drawing layer isn't captioned

    fake = FakeCaptioner()
    run_job(pg, client, scene["org"]["id"], pid, fake)
    assert fake.seen == [(data, "image/jpeg")]                                # decrypted, in memory
    run_job(pg, client, scene["org"]["id"], pid, fake)
    assert len(fake.seen) == 1                                                 # same model: not again
    run_job(pg, client, scene["org"]["id"], drawing.json()["id"], fake)
    assert len(fake.seen) == 1

    got = client.get(f"/api/v1/photos/{pid}", headers=c.read).json()
    cap = got["caption"]
    assert cap["text"] == "A wooden pole snapped at the base, with a primary wire on the road."
    assert (cap["equipment"], cap["damage"], cap["machine_made"], cap["model"]) == \
        (["pole", "conductor"], ["broken_pole", "wire_down"], True, "fake-vl")
    conforms(got, "Photo")
    listed = client.get("/api/v1/photos", headers=c.read, params={"flag_id": flag["id"]}).json()["photos"]
    assert [p["caption"] is not None for p in listed] == [True, False]       # the photo, then its drawing

    # Severity is the scouter's and the dispatcher's: a caption saying "wire down" changes nothing.
    f = client.get(f"/api/v1/hazard-flags/{flag['id']}", headers=c.read).json()
    assert (f["severity"], f["hazard_type"]) == ("low", "flooding")

    item = superuser.execute("SELECT type, severity, headline, body, refs FROM app.feed_item WHERE org_id = %s "
                             "AND type = 'photo_captioned'", (scene["org"]["id"],)).fetchall()
    assert len(item) == 1
    t, sev, headline, body, refs = item[0]
    assert (t, sev, refs["photo_id"], refs["flag_id"]) == ("photo_captioned", "info", pid, flag["id"])
    assert headline == f"Photo (machine caption): {cap['text']}" and body["machine_made"] is True

    for q, hit in (("snapped pole", True), ("wire down", True), ("broken", True), ('"pole snapped"', True),
                   ("transformer", False), ("pole -wire", False)):
        found = client.get("/api/v1/photos/search", headers=c.read, params={"q": q})
        assert found.status_code == 200, found.text
        assert [p["id"] for p in found.json()["photos"]] == ([pid] if hit else []), q
    conforms(client.get("/api/v1/photos/search", headers=c.read, params={"q": "pole"}).json()["photos"][0], "Photo")
    assert client.get("/api/v1/photos/search", headers=c.read, params={"q": "x"}).status_code == 400
    # Another org's caller finds nothing of org_s's.
    assert client.get("/api/v1/photos/search", headers=Caller(client).read,
                      params={"q": "pole"}).json()["photos"] == []


def test_without_a_model_or_once_the_file_is_gone_nothing_is_written(client, pg, superuser, scene):
    set_tenant(scene["org"]["slug"], pg["migrate"], {"photo_captions": True})
    r = photo_put(scene["c"], scene["device"], flag_id=scene["flag"]["id"], where=(-100.5, 35.5))
    pid = r.json()["id"]
    run_job(pg, client, scene["org"]["id"], pid, None)                      # no FV_LLM_URL
    superuser.execute("UPDATE app.photo SET content_deleted_at = now() WHERE id = %s", (pid,))
    fake = FakeCaptioner()
    run_job(pg, client, scene["org"]["id"], pid, fake)
    assert fake.seen == []
    assert superuser.execute("SELECT count(*) FROM app.photo_caption WHERE photo_id = %s", (pid,)).fetchone()[0] == 0


def test_a_refusing_model_leaves_the_photo_uncaptioned(client, pg, superuser, scene):
    set_tenant(scene["org"]["slug"], pg["migrate"], {"photo_captions": True})
    pid = photo_put(scene["c"], scene["device"], flag_id=scene["flag"]["id"], where=(-100.5, 35.5)).json()["id"]

    class Refuses(FakeCaptioner):
        async def caption(self, data, content_type):
            raise captions.CaptionerRefused("no --mmproj")
    run_job(pg, client, scene["org"]["id"], pid, Refuses())                  # logged, not retried, no row
    assert superuser.execute("SELECT count(*) FROM app.photo_caption WHERE photo_id = %s", (pid,)).fetchone()[0] == 0


def test_retention_deletes_the_caption_and_its_feed_item_with_the_file(client, pg, superuser, scene):
    set_tenant(scene["org"]["slug"], pg["migrate"], {"photo_captions": True})
    org = scene["org"]["id"]
    pid = photo_put(scene["c"], scene["device"], flag_id=scene["flag"]["id"], where=(-100.5, 35.5)).json()["id"]
    run_job(pg, client, org, pid, FakeCaptioner())
    assert client.get("/api/v1/photos/search", headers=scene["c"].read, params={"q": "pole"}).json()["photos"]
    superuser.execute("INSERT INTO app.retention_rule (org_id, data_type, days, updated_by) VALUES (%s, 'photo', 1, %s)",
                      (org, uuid.uuid4()))

    async def go():
        db = Database(pg["app"])
        await db.open()
        try:
            return await retention.run_org(db, client.app.state.store, org, now=datetime.now(UTC) + timedelta(days=2))
        finally:
            await db.close()
    asyncio.run(go())
    assert superuser.execute("SELECT content_deleted_at IS NOT NULL FROM app.photo WHERE id = %s", (pid,)).fetchone()[0]
    assert superuser.execute("SELECT count(*) FROM app.photo_caption WHERE photo_id = %s", (pid,)).fetchone()[0] == 0
    assert superuser.execute("SELECT count(*) FROM app.feed_item WHERE type = 'photo_captioned' "
                             "AND refs->>'photo_id' = %s", (pid,)).fetchone()[0] == 0
    assert client.get(f"/api/v1/photos/{pid}", headers=scene["c"].read).json()["caption"] is None
