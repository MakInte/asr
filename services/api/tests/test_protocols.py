"""Protocol retrieval (Rscribe plan T7.26; protocols.py): guide text and chunks, quote checks, the
`fv:index_guide` and `fv:protocols` jobs, `POST /protocols/ask` and a report's refs.

The models are faked: `HashEmbedder` (test_embed) gives texts that share words similar vectors, and
`PickCiter` quotes the first excerpt holding a phrase it's told to look for. The real models' figures are in
evals/protocols (fieldvoice-protocol-eval).
"""

from __future__ import annotations

import asyncio
import json
import threading
import uuid
from http.server import BaseHTTPRequestHandler, HTTPServer

import pytest

from fieldvoice_api import admin, embed, jobqueue, protocols
from fieldvoice_api.db import Database
from fieldvoice_api.pipeline.extract import ExtractorUnavailable

from .conftest import Caller, make_settings
from .test_embed import HashEmbedder
from .test_photos import org_h  # noqa: F401 - fixture
from .test_reports import stub_report

GUIDE_MD = """# Storm safety

Read this before any storm patrol.

## 4 Hazards

### 4.2 Downed conductors

Keep everyone at least 35 feet back from a downed conductor and treat it as energized
until a qualified crew grounds it. Call dispatch with the pole number.

Never drive over a downed wire.

### 4.3 Trees on lines

Do not touch a tree that is in contact with a line. Report the span and the nearest pole.

```
# not a heading: inside a code fence
```

## 5 Equipment

Check the hot stick's last test date before each shift.
"""


# ---- text and chunks ---------------------------------------------------------------------------


def test_markdown_chunks_keep_their_heading_path_and_are_slices_of_the_text():
    cs = protocols.chunks(GUIDE_MD, markdown=True)
    paths = [c.section_path for c in cs]
    assert paths == ["Storm safety", "Storm safety > 4 Hazards > 4.2 Downed conductors",
                     "Storm safety > 4 Hazards > 4.3 Trees on lines", "Storm safety > 5 Equipment"]
    for c in cs:
        assert GUIDE_MD[c.char_start:c.char_end] == c.text
    assert [c.seq for c in cs] == [0, 1, 2, 3]
    assert "35 feet" in cs[1].text and "Never drive" in cs[1].text      # two paragraphs, one chunk
    assert "not a heading" in cs[2].text                                 # the fence isn't cut


def test_a_long_section_is_cut_into_overlapping_chunks_of_at_most_max_words():
    words = [f"w{i}" for i in range(700)]
    text = "# Long\n\n" + " ".join(words) + "\n\nShort tail paragraph here.\n"
    cs = protocols.chunks(text, markdown=True)
    sizes = [len(c.text.split()) for c in cs]
    assert max(sizes) <= protocols.MAX_WORDS and len(cs) >= 3
    assert cs[0].text.split()[-protocols.OVERLAP_WORDS:] == cs[1].text.split()[:protocols.OVERLAP_WORDS]
    assert all(text[c.char_start:c.char_end] == c.text for c in cs)
    assert cs[-1].text.endswith("Short tail paragraph here.")


def test_numbered_headings_in_plain_text_but_not_numbered_steps():
    text = ("1 General\nAll crews read this.\n\n4 Hazards\n4.2 Downed conductors\n"
            "1. Call dispatch first.\nStay 35 feet back from the wire at all times.\n")
    assert [t for _, _, t in protocols.headings(text, markdown=False)] == [
        "1 General", "4 Hazards", "4.2 Downed conductors"]
    last = protocols.chunks(text, markdown=False)[-1]
    assert last.section_path == "4 Hazards > 4.2 Downed conductors" and "35 feet" in last.text


def tiny_pdf(lines: list[str]) -> bytes:
    """A one-page PDF with a text layer: each line a text-showing operation, so pypdf reads it back."""
    ops = ["BT /F1 11 Tf 72 720 Td 14 TL"] + [f"({s}) Tj T*" for s in lines] + ["ET"]
    stream = "\n".join(ops).encode()
    objs = [b"<< /Type /Catalog /Pages 2 0 R >>",
            b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R "
            b"/Resources << /Font << /F1 5 0 R >> >> >>",
            b"<< /Length %d >>\nstream\n" % len(stream) + stream + b"\nendstream",
            b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"]
    out, offsets = bytearray(b"%PDF-1.4\n"), []
    for i, o in enumerate(objs, 1):
        offsets.append(len(out))
        out += b"%d 0 obj\n" % i + o + b"\nendobj\n"
    xref = len(out)
    out += b"xref\n0 %d\n0000000000 65535 f \n" % (len(objs) + 1)
    out += b"".join(b"%010d 00000 n \n" % o for o in offsets)
    out += b"trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n" % (len(objs) + 1, xref)
    return bytes(out)


def test_a_pdf_text_layer_is_read_and_cut_at_numbered_headings():
    data = tiny_pdf(["4 Hazards", "4.2 Downed conductors", "Keep everyone at least 35 feet back.",
                     "4.3 Trees on lines", "Do not touch a tree in contact with a line."])
    text, note = protocols.extract_text(data, "application/pdf")
    assert note is None and "35 feet" in text
    cs = protocols.chunks(text, markdown=False)
    assert [c.section_path for c in cs] == ["4 Hazards > 4.2 Downed conductors", "4 Hazards > 4.3 Trees on lines"]
    assert protocols.extract_text(tiny_pdf([]), "application/pdf") == (
        None, "the PDF has no text layer (a scan?); there is no OCR")
    assert protocols.extract_text(b"not a pdf at all", "application/pdf")[0] is None
    assert protocols.extract_text(b"\x89PNG", "image/png") == (None, "image/png has no text to search")


# ---- quotes --------------------------------------------------------------------------------------


def found(label: str, text: str, start: int = 100) -> protocols.Found:
    return protocols.Found(label, f"gck_{label}", "gde_1", "Storm safety", 2, "4.2 Downed conductors", start,
                           text, 0.9)


def test_locate_takes_exact_or_whitespace_only_differences_and_nothing_else():
    text = "Keep everyone at least 35 feet back from a downed conductor and treat it as energized\nuntil grounded."
    assert protocols.locate("at least 35 feet back", text) == (14, 35)
    s, e = protocols.locate("“treat it as  energized until grounded.”", text)
    assert text[s:e] == "treat it as energized\nuntil grounded."
    assert protocols.locate("at least 50 feet back", text) is None      # a changed word
    assert protocols.locate("35 feet", text) is None                     # too short to mean anything
    assert protocols.locate("Keep everyone back", text) is None          # words left out in the middle


def test_check_keeps_the_guides_own_characters_and_counts_the_rest():
    a = found("c1", "Keep everyone at least 35 feet back from a downed conductor.\nCall dispatch.", 500)
    b = found("c2", "Never drive over a downed wire.")
    kept, dropped = protocols.check([
        {"chunk": "c1", "quote": "at least 35 feet back from a  downed conductor."},
        {"chunk": "c1", "quote": "at least 35 feet back from a downed conductor."},    # the same place again
        {"chunk": "c2", "quote": "Keep everyone at least 35 feet back"},               # in c1, not c2
        {"chunk": "c9", "quote": "Never drive over a downed wire."},                   # no such excerpt
        {"chunk": "c2", "quote": "Never drive over a downed wire."}], [a, b])
    assert dropped == 2
    assert [k["quote"] for k in kept] == ["at least 35 feet back from a downed conductor.",
                                          "Never drive over a downed wire."]
    assert kept[0] == {"guide_id": "gde_1", "guide_title": "Storm safety", "version": 2,
                       "section": "4.2 Downed conductors", "quote": "at least 35 feet back from a downed conductor.",
                       "offset": 514, "length": 46, "chunk_id": "gck_c1"}


def test_report_query_reads_summary_hazard_and_asset_type():
    assert protocols.report_query({"title": "Wire down", "fields": {
        "summary": "Primary down across Elm.", "hazard": "wire_down", "asset_type": "conductor"}}) \
        == "Primary down across Elm. Hazard: wire down. Equipment: conductor."
    assert protocols.report_query({"title": "Tree", "fields": {}}) == "Tree"
    assert protocols.report_query({"title": "", "fields": {"hazard": "fire"}}) == ""


class _Chat(BaseHTTPRequestHandler):
    seen: list[dict] = []
    reply: object = None

    def do_POST(self):  # noqa: N802
        _Chat.seen.append(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))
        out = json.dumps({"choices": [{"message": {"content": json.dumps(_Chat.reply)}}]}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(out)))
        self.end_headers()
        self.wfile.write(out)

    def log_message(self, *a):
        pass


def test_llm_citer_holds_the_model_to_the_schema():
    srv = HTTPServer(("127.0.0.1", 0), _Chat)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    try:
        c = protocols.LlmCiter(f"http://127.0.0.1:{srv.server_port}/v1", "qwen3-vl")
        fs = [found("c1", "x"), found("c2", "y")]
        _Chat.reply = {"refs": [{"chunk": "c2", "quote": "y y y"}]}
        assert asyncio.run(c.cite("wire down", fs)) == [{"chunk": "c2", "quote": "y y y"}]
        sent = _Chat.seen[-1]
        assert sent["response_format"]["json_schema"]["schema"] == protocols.cite_schema(["c1", "c2"])
        assert "[c2] Storm safety — 4.2 Downed conductors\ny" in sent["messages"][1]["content"]
        _Chat.reply = {"answer": "Stay back.", "refs": []}
        assert asyncio.run(c.ask("how far?", fs)) == ("Stay back.", [])
        _Chat.reply = {"refs": [{"chunk": "c7", "quote": "made up"}]}        # not a label it was given
        with pytest.raises(ExtractorUnavailable, match="schema"):
            asyncio.run(c.cite("wire down", fs))
    finally:
        srv.shutdown()


# ---- the jobs and the api -------------------------------------------------------------------------


class PickCiter:
    """Quotes, from the first excerpt holding `phrase`, the sentence it is in (with its spaces doubled, as a
    model copying from a PDF might), and makes one quote up."""
    model = "pick-test"

    def __init__(self, phrase: str, answer: str | None = "Stay at least 35 feet back.") -> None:
        self.phrase, self.answer, self.calls = phrase, answer, []

    def _refs(self, found):
        self.calls.append([f.text for f in found])
        hit = next((f for f in found if self.phrase in f.text), None)
        if hit is None:
            return []
        sentence = next(s for s in hit.text.replace("\n", " ").split(". ") if self.phrase in s)
        return [{"chunk": hit.label, "quote": sentence.replace(" ", "  ")},
                {"chunk": hit.label, "quote": "Wear a hard hat at all times on site."}]

    async def cite(self, report, found):
        return self._refs(found)

    async def ask(self, question, found):
        refs = self._refs(found)
        return (self.answer if refs else None), refs


def run(pg, store, coro_fn, **models):
    async def inner():
        db = Database(pg["app"])
        await db.open()
        jobqueue.bind(jobqueue.Resources(db, store, make_settings(pg), **models))
        try:
            return await coro_fn()
        finally:
            jobqueue.bind(None)
            await db.close()
    return asyncio.run(inner())


def queued(superuser, task: str, **args) -> int:
    where = " AND ".join(f"args->>'{k}' = %s" for k in args)
    return superuser.execute(f"SELECT count(*) FROM jobs.procrastinate_jobs WHERE task_name = %s AND status = 'todo' "
                             f"AND {where}", (task, *map(str, args.values()))).fetchone()[0]


@pytest.fixture
def guide(client, pg, store, superuser, org_h):
    """org-h's indexed and embedded storm guide (for everyone) and a line-crew guide; the guides earlier runs
    indexed are retired, so retrieval sees only these."""
    superuser.execute("UPDATE app.guide SET retired_at = now() WHERE org_id = %s AND retired_at IS NULL "
                      "AND id IN (SELECT guide_id FROM app.guide_chunk)", (org_h,))
    boss = Caller(client, org="H", roles=("supervisor",))
    line = f"line_{uuid.uuid4().hex[:6]}"
    admin.add_work_function("org-h", line, line, url=pg["migrate"])
    made = {}
    for key, title, wf, text in (
            ("storm", "Storm safety", [], GUIDE_MD),
            ("line", "Line crew: hot sticks", [line],
             "# Hot sticks\n\nWipe the hot stick with a silicone cloth and test it every six months.\n")):
        g = client.post("/api/v1/guides", headers=boss.read, json={"title": title, "work_functions": wf}).json()
        r = client.put(f"/api/v1/guides/{g['id']}/file", content=text.encode(),
                       headers={**boss.read, "Content-Type": "text/markdown"})
        assert r.status_code == 201, r.text
        assert r.json()["versions"][-1]["index"] is None                   # not indexed yet
        assert queued(superuser, "fv:index_guide", guide_id=g["id"], version=1) == 1
        made[key] = g["id"]
    fake = HashEmbedder()
    for gid in made.values():
        run(pg, store, lambda gid=gid: protocols.index_guide(org_id=str(org_h), guide_id=gid, version=1))
        run(pg, store, lambda gid=gid: protocols.index_guide(org_id=str(org_h), guide_id=gid, version=1))  # once
        for (cid,) in superuser.execute("SELECT id FROM app.guide_chunk WHERE guide_id = %s", (gid,)).fetchall():
            assert queued(superuser, "fv:embed", kind="guide_chunk", owner_id=cid) == 1
            run(pg, store, lambda cid=cid: embed.embed(org_id=str(org_h), kind="guide_chunk", owner_id=cid),
                embedder=fake)
    yield {"ids": made, "boss": boss, "line": line, "embedder": fake, "org": org_h}
    superuser.execute("UPDATE app.guide SET retired_at = now() WHERE id = ANY(%s)", (list(made.values()),))


def test_an_upload_is_indexed_once_and_its_version_says_so(client, superuser, guide):
    gid = guide["ids"]["storm"]
    rows = superuser.execute("SELECT seq, section_path, text, char_start, char_end FROM app.guide_chunk "
                             "WHERE guide_id = %s ORDER BY seq", (gid,)).fetchall()
    want = protocols.chunks(GUIDE_MD, markdown=True)
    assert [(r[0], r[1], r[2], r[3], r[4]) for r in rows] == [
        (c.seq, c.section_path, c.text, c.char_start, c.char_end) for c in want]
    listed = client.get("/api/v1/guides", headers=guide["boss"].read).json()["guides"]
    v = next(g for g in listed if g["id"] == gid)["versions"][0]
    assert v["index"]["chunks"] == len(want) and v["index"]["note"] is None and v["index"]["at"]
    texts = superuser.execute("SELECT count(*) FROM app.text_embedding WHERE owner_kind = 'guide_chunk' "
                              "AND owner_id IN (SELECT id FROM app.guide_chunk WHERE guide_id = %s)", (gid,)).fetchone()
    assert texts[0] == len(want)


def test_a_filed_report_gets_checked_refs_and_reads_them_back(stub_client, pg, store, superuser, guide):
    w = Caller(stub_client, org="H")
    _, rpt = stub_report(w, "hazard-pin")
    assert queued(superuser, "fv:protocols", report_id=rpt["id"]) == 1     # filing queued it
    superuser.execute("UPDATE app.report SET body = jsonb_set(body, '{fields,summary}', to_jsonb(%s::text)) "
                      "WHERE id = %s", ("Downed conductor across the road at pole 4471, arcing.", rpt["id"]))
    assert stub_client.get(f"/api/v1/reports/{rpt['id']}/protocols", headers=w.read).status_code == 404

    citer = PickCiter("35 feet")
    go = lambda: run(pg, store, lambda: protocols.report_refs(org_id=str(guide["org"]), report_id=rpt["id"]),  # noqa: E731
                     embedder=guide["embedder"], citer=citer)
    go()
    r = stub_client.get(f"/api/v1/reports/{rpt['id']}/protocols", headers=w.read)
    assert r.status_code == 200, r.text
    out = r.json()
    assert out["dropped"] == 1 and out["model"] == "hash-test|pick-test"
    (ref,) = out["refs"]
    assert ref["guide_id"] == guide["ids"]["storm"] and ref["version"] == 1
    assert ref["section"] == "Storm safety > 4 Hazards > 4.2 Downed conductors"
    assert ref["quote"] == ("Keep everyone at least 35 feet back from a downed conductor and treat it as energized\n"
                            "until a qualified crew grounds it")
    assert GUIDE_MD[ref["offset"]:ref["offset"] + ref["length"]] == ref["quote"]   # a place in the guide
    detail = stub_client.get(f"/api/v1/reports/{rpt['id']}", headers=w.read).json()
    assert detail["protocols"]["refs"] == out["refs"]

    go()
    assert len(citer.calls) == 1                     # the same query and models: not looked up again
    other = Caller(stub_client, org="H")
    assert stub_client.get(f"/api/v1/reports/{rpt['id']}/protocols", headers=other.read).status_code == 404
    assert stub_client.get("/api/v1/reports/rpt_nope/protocols", headers=w.read).status_code == 404


def test_without_models_the_refs_job_does_nothing(stub_client, pg, store, superuser, guide):
    _, rpt = stub_report(Caller(stub_client, org="H"), "hazard-pin")
    run(pg, store, lambda: protocols.report_refs(org_id=str(guide["org"]), report_id=rpt["id"]))
    assert superuser.execute("SELECT count(*) FROM app.report_protocol WHERE report_id = %s",
                             (rpt["id"],)).fetchone()[0] == 0


def test_ask_answers_from_the_guides_the_caller_may_read(client, pg, guide):
    w = Caller(client, org="H")
    q = {"question": "How far back do I stay from a downed conductor?"}
    r = client.post("/api/v1/protocols/ask", headers=w.read, json=q)
    assert r.status_code == 503, r.text                          # no models configured
    app = client.app
    app.state.embedder, app.state.citer = guide["embedder"], PickCiter("35 feet")
    try:
        r = client.post("/api/v1/protocols/ask", headers=w.read, json=q)
        assert r.status_code == 200, r.text
        a = r.json()
        assert a["covered"] is True and a["answer"] == "Stay at least 35 feet back." and a["dropped"] == 1
        (c,) = a["citations"]
        assert (c["doc_id"], c["version"], c["title"]) == (guide["ids"]["storm"], "1", "Storm safety")
        assert GUIDE_MD[c["offset"]:c["offset"] + c["length"]] == c["quote"]

        # The hot-stick guide is for the line crew: a worker without that work function never sees it.
        app.state.citer = PickCiter("silicone cloth", answer="Wipe it with a silicone cloth.")
        hot = {"question": "How do I clean a hot stick with a silicone cloth?"}
        a = client.post("/api/v1/protocols/ask", headers=w.read, json=hot).json()
        assert a == {"question": hot["question"], "answer": None, "covered": False, "refused": False,
                     "dropped": 0, "citations": []}
        lineman = Caller(client, org="H")
        assert client.get("/api/v1/config", headers=lineman.read).status_code == 200
        admin.set_access("org-h", lineman.sub, [guide["line"]], None, url=pg["migrate"])
        a = client.post("/api/v1/protocols/ask", headers=lineman.read, json=hot).json()
        assert a["covered"] is True and a["citations"][0]["doc_id"] == guide["ids"]["line"]
        a = client.post("/api/v1/protocols/ask", headers=guide["boss"].read, json=hot).json()
        assert a["covered"] is True                              # a supervisor reads every guide

        app.state.citer = PickCiter("no excerpt says this")
        a = client.post("/api/v1/protocols/ask", headers=w.read, json=q).json()
        assert a["covered"] is False and a["answer"] is None    # an answer with no quote is no answer
        assert client.post("/api/v1/protocols/ask", headers=w.read, json={"question": "x"}).status_code == 422
    finally:
        del app.state.embedder, app.state.citer
