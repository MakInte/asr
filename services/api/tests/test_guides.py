"""Field guides (plan 3.6), in org-h. Work function codes are unique per run (the database may be reused)."""

from __future__ import annotations

import uuid

import pytest

from fieldvoice_api import admin

from .conftest import Caller
from .test_photos import org_h  # noqa: F401 - fixture

PDF1 = b"%PDF-1.7\n% pole setting, first edition\n%%EOF\n"
PDF2 = b"%PDF-1.7\n% pole setting, second edition with guying\n%%EOF\n"


@pytest.fixture(scope="module")
def functions(pg, org_h):
    run = uuid.uuid4().hex[:6]
    codes = {"line": f"line_{run}", "veg": f"veg_{run}"}
    for code in codes.values():
        admin.add_work_function("org-h", code, code, url=pg["migrate"])
    return codes


def worker_with(client, pg, *codes: str) -> Caller:
    c = Caller(client, org="H")
    assert client.get("/api/v1/config", headers=c.read).status_code == 200   # signs in once
    admin.set_access("org-h", c.sub, list(codes), None, url=pg["migrate"])
    return c


def mine(c: Caller, ids) -> dict:
    r = c.client.get("/api/v1/guides/manifest", headers=c.read)
    assert r.status_code == 200, r.text
    return {g["id"]: g for g in r.json()["guides"] if g["id"] in ids} | {"etag": r.json()["etag"]}


def upload(boss: Caller, gid: str, data: bytes, ctype: str = "application/pdf"):
    return boss.client.put(f"/api/v1/guides/{gid}/file", content=data, headers={**boss.read, "Content-Type": ctype})


def test_a_version_bump_reaches_the_manifest_and_old_versions_stay(client, pg, org_h, functions):
    boss = Caller(client, org="H", roles=("supervisor",))
    lineman = worker_with(client, pg, functions["line"])
    g = client.post("/api/v1/guides", headers=boss.read,
                    json={"title": "Setting a pole", "work_functions": [functions["line"]]}).json()
    assert g["current_version"] is None and g["versions"] == []
    assert g["id"] not in mine(lineman, [g["id"]]), "no file yet: not in the manifest"

    r = upload(boss, g["id"], PDF1)
    assert r.status_code == 201 and r.json()["current_version"] == 1
    m1 = mine(lineman, [g["id"]])
    assert m1[g["id"]]["version"] == 1 and m1[g["id"]]["size"] == len(PDF1)
    same = client.get("/api/v1/guides/manifest", headers={**lineman.read, "If-None-Match": m1["etag"]})
    assert same.status_code == 304

    r = upload(boss, g["id"], PDF2)
    assert r.json()["current_version"] == 2 and [v["version"] for v in r.json()["versions"]] == [1, 2]
    bumped = client.get("/api/v1/guides/manifest", headers={**lineman.read, "If-None-Match": m1["etag"]})
    assert bumped.status_code == 200 and bumped.json()["etag"] != m1["etag"]
    entry = next(x for x in bumped.json()["guides"] if x["id"] == g["id"])
    assert entry["version"] == 2 and entry["sha256"] != m1[g["id"]]["sha256"]
    assert client.get(entry["href"], headers=lineman.read).content == PDF2
    old = client.get(f"/api/v1/guides/{g['id']}/versions/1/content", headers=lineman.read)
    assert old.status_code == 200 and old.content == PDF1, "a phone on version 1 can still fetch it"


def test_a_new_file_or_a_change_tells_phones_to_resync(client, pg, org_h, functions, superuser):
    boss = Caller(client, org="H", roles=("supervisor",))
    g = client.post("/api/v1/guides", headers=boss.read, json={"title": "Guying"}).json()

    def guide_events_since(seq):
        return superuser.execute("SELECT audience FROM app.event WHERE org_id = %s AND seq > %s AND type = 'guide' "
                                 "ORDER BY seq", (org_h, seq)).fetchall()

    def head():
        return superuser.execute("SELECT coalesce(max(seq), 0) FROM app.event WHERE org_id = %s", (org_h,)).fetchone()[0]

    before = head()
    assert upload(boss, g["id"], PDF1).status_code == 201
    assert sorted(r[0] for r in guide_events_since(before)) == ["dashboard", "device"]
    before = head()
    assert client.patch(f"/api/v1/guides/{g['id']}", headers=boss.read, json={"retired": True}).status_code == 200
    assert sorted(r[0] for r in guide_events_since(before)) == ["dashboard", "device"]


def test_each_worker_gets_the_guides_for_their_work_functions(client, pg, org_h, functions):
    boss = Caller(client, org="H", roles=("supervisor",))
    lineman, trimmer = worker_with(client, pg, functions["line"]), worker_with(client, pg, functions["veg"])
    made = {}
    for title, wf in (("Everyone: storm safety", []), ("Line: grounding", [functions["line"]]),
                      ("Vegetation: chipper", [functions["veg"]])):
        made[title] = client.post("/api/v1/guides", headers=boss.read, json={"title": title, "work_functions": wf}).json()
        assert upload(boss, made[title]["id"], PDF1).status_code == 201
    ids = [g["id"] for g in made.values()]
    see = lambda c: {g["title"] for k, g in mine(c, ids).items() if k != "etag"}  # noqa: E731
    assert see(lineman) == {"Everyone: storm safety", "Line: grounding"}
    assert see(trimmer) == {"Everyone: storm safety", "Vegetation: chipper"}
    assert see(boss) == set(made)
    chipper = made["Vegetation: chipper"]["id"]
    assert client.get(f"/api/v1/guides/{chipper}/versions/1/content", headers=lineman.read).status_code == 404

    r = client.patch(f"/api/v1/guides/{made['Line: grounding']['id']}", headers=boss.read, json={"retired": True})
    assert r.status_code == 200 and r.json()["retired"] is True
    assert see(lineman) == {"Everyone: storm safety"}, "retired guides leave the manifest"
    r = client.patch(f"/api/v1/guides/{chipper}", headers=boss.read,
                     json={"work_functions": [functions["veg"], functions["line"]]})
    assert see(lineman) == {"Everyone: storm safety", "Vegetation: chipper"}


def test_only_supervisors_and_admins_manage_guides(client, pg, org_h, functions):
    boss, worker = Caller(client, org="H", roles=("admin",)), Caller(client, org="H")
    assert client.get("/api/v1/work-functions", headers=worker.read).status_code == 403
    offered = client.get("/api/v1/work-functions", headers=boss.read).json()["work_functions"]
    assert {"code": functions["line"], "name": functions["line"]} in offered
    assert client.post("/api/v1/guides", headers=worker.read, json={"title": "x"}).status_code == 403
    assert client.get("/api/v1/guides", headers=worker.read).status_code == 403
    r = client.post("/api/v1/guides", headers=boss.read, json={"title": "x", "work_functions": ["no_such_fn"]})
    assert (r.status_code, r.json()["code"]) == (422, "unknown_work_function")
    g = client.post("/api/v1/guides", headers=boss.read, json={"title": "Bad files"}).json()
    assert upload(boss, g["id"], b"not a pdf").status_code == 415
    assert upload(boss, g["id"], b"<script>", "text/html").status_code == 415
    assert upload(worker, g["id"], PDF1).status_code == 403
    assert upload(boss, g["id"], b"# Steps\n1. Look up\n", "text/markdown").status_code == 201
    listed = client.get("/api/v1/guides", headers=boss.read).json()["guides"]
    assert next(x for x in listed if x["id"] == g["id"])["versions"][0]["content_type"] == "text/markdown"
