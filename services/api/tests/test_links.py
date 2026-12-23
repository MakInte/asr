"""Fault links and groups (Rscribe plan T7.21; links.py, migration 0044). All synthetic."""

from __future__ import annotations

import asyncio
import itertools

import pytest

from fieldvoice_api import links
from fieldvoice_api.db import Database

from .conftest import Caller

# Somewhere no other test files faults: [lon, lat]; each test takes its own spot.
LON, LAT = -112.0, 47.0
SPOTS = itertools.count(1)


def spot() -> tuple[float, float]:
    return LON + next(SPOTS) * 0.05, LAT


def file(c: Caller, where: tuple[float, float], hazard: str = "wire_down", dx: float = 0.0) -> dict:
    r = c.client.post("/api/v1/hazard-flags", headers=c.read, json={
        "hazard_type": hazard, "severity": "high", "confirm_new": True,
        "point": {"type": "Point", "coordinates": [where[0] + dx, where[1]]}})
    assert r.status_code == 201, r.text
    return r.json()


def flag(c: Caller, fid: str) -> dict:
    r = c.client.get(f"/api/v1/hazard-flags/{fid}", headers=c.read)
    assert r.status_code == 200, r.text
    return r.json()


def link(c: Caller, a: str, b: str, kind: str = "duplicate", **kw):
    return c.client.post("/api/v1/fault-links", headers=c.read, json={"a": a, "b": b, "kind": kind, **kw})


def in_org(pg, superuser, fid: str, call):
    org = superuser.execute("SELECT org_id FROM app.hazard_flag WHERE id = %s", (fid,)).fetchone()[0]

    async def go():
        db = Database(pg["app"])
        await db.open()
        try:
            async with db.tx(org) as conn:
                return await call(conn, org)
        finally:
            await db.close()
    return asyncio.run(go())


def suggest(pg, superuser, x: str, y: str, kind: str = "duplicate") -> str | None:
    org = superuser.execute("SELECT org_id FROM app.hazard_flag WHERE id = %s", (x,)).fetchone()[0]

    async def go():
        db = Database(pg["app"])
        await db.open()
        try:
            async with db.tx(org) as conn:
                return await links.suggest(conn, org, x, y, kind, score=0.8, reasons=["40 ft apart", "same hazard"])
        finally:
            await db.close()
    return asyncio.run(go())


@pytest.fixture
def people(client):
    return {"worker": Caller(client), "disp": Caller(client, roles=("dispatcher",)),
            "boss": Caller(client, roles=("supervisor",)), "auditor": Caller(client, roles=("auditor",))}


def test_a_duplicate_link_by_hand_groups_the_later_fault_under_the_earlier(client, people):
    w, disp = people["worker"], people["disp"]
    here = spot()
    first, second = file(w, here), file(w, here, dx=0.0001)
    r = link(disp, second["id"], first["id"], note="same span")
    assert r.status_code == 201, r.text
    lk = r.json()
    assert (lk["a"], lk["b"]) == tuple(sorted((first["id"], second["id"])))
    assert (lk["kind"], lk["state"], lk["note"]) == ("duplicate", "confirmed", "same span")
    assert lk["decided_by"] == lk["created_by"] and lk["decided_at"]

    one, two = flag(w, first["id"]), flag(w, second["id"])
    assert one["status"] == "reported" and one["duplicate_of"] is None
    assert two["status"] == "duplicate" and two["duplicate_of"] == first["id"] and two["version"] == 2
    assert one["group_id"] == two["group_id"] and one["group_id"].startswith("grp_")
    assert [h["to"] for h in two["history"]] == ["reported", "duplicate"]

    g = client.get(f"/api/v1/fault-groups/{one['group_id']}", headers=w.read).json()
    assert g["primary_flag_id"] == first["id"] and g["state"] == "confirmed" and g["dissolved_at"] is None
    assert [m["id"] for m in g["members"]] == [first["id"], second["id"]]
    assert [x["id"] for x in g["links"]] == [lk["id"]]

    # Again: the pair is already linked and nothing moves.
    again = link(disp, first["id"], second["id"])
    assert again.status_code == 200 and again.json()["id"] == lk["id"]
    assert flag(w, second["id"])["version"] == 2

    listed = client.get(f"/api/v1/hazard-flags/{first['id']}/links", headers=w.read).json()
    assert listed["group"]["id"] == g["id"] and [x["other"] for x in listed["links"]] == [second["id"]]


def test_a_new_report_joins_the_group_and_duplicate_of_names_the_primary(client, people):
    w, disp = people["worker"], people["disp"]
    here = spot()
    first, second, third = file(w, here), file(w, here, dx=0.0001), file(w, here, dx=0.0002)
    assert link(disp, first["id"], second["id"]).status_code == 201
    gid = flag(w, first["id"])["group_id"]

    # Marked a duplicate of a member, through the transition: it joins the group under the primary.
    r = client.post(f"/api/v1/hazard-flags/{third['id']}/transitions", headers={**w.read, "If-Match": '"1"'},
                    json={"to": "duplicate", "duplicate_of": first["id"]})
    assert r.status_code == 200, r.text
    assert (r.json()["duplicate_of"], r.json()["group_id"]) == (first["id"], gid)
    links_of = client.get(f"/api/v1/hazard-flags/{third['id']}/links", headers=w.read).json()["links"]
    assert [(x["other"], x["kind"], x["state"]) for x in links_of] == [(first["id"], "duplicate", "confirmed")]

    # Pointing at a member, not the primary, is refused as before (it is itself a duplicate).
    fourth = file(w, here, dx=0.0003)
    r = client.post(f"/api/v1/hazard-flags/{fourth['id']}/transitions", headers={**w.read, "If-Match": '"1"'},
                    json={"to": "duplicate", "duplicate_of": second["id"]})
    assert (r.status_code, r.json()["code"]) == (409, "invalid_transition")



def test_a_suggestion_is_a_feed_item_and_a_rejected_pair_is_never_suggested_again(client, pg, superuser, people):
    w, disp = people["worker"], people["disp"]
    here = spot()
    first, second = file(w, here), file(w, here, dx=0.0001)
    lid = suggest(pg, superuser, second["id"], first["id"])
    assert lid and lid.startswith("lnk_")
    item = superuser.execute("SELECT headline, refs, body FROM app.feed_item WHERE type = 'link_suggested' "
                             "AND refs->>'link_id' = %s", (lid,)).fetchone()
    assert item[0] == "Possible duplicate: wire down fault 25 ft from a wire down fault", item[0]
    assert item[1] == {"flag_id": second["id"], "other_flag_id": first["id"], "link_id": lid}
    assert item[2]["reasons"] == ["40 ft apart", "same hazard"] and item[2]["score"] == pytest.approx(0.8)
    got = client.get(f"/api/v1/fault-links/{lid}", headers=w.read).json()
    assert (got["state"], got["created_by"], got["decided_at"]) == ("suggested", None, None)

    assert suggest(pg, superuser, first["id"], second["id"]) is None      # one suggestion per pair and kind
    assert suggest(pg, superuser, first["id"], second["id"], "related")   # another kind is another link

    r = client.post(f"/api/v1/fault-links/{lid}/reject", headers=disp.read, json={"note": "two spans apart"})
    assert r.status_code == 200 and r.json()["state"] == "rejected" and r.json()["note"] == "two spans apart"
    assert suggest(pg, superuser, second["id"], first["id"]) is None      # remembered
    assert flag(w, second["id"])["status"] == "reported"

    # A person may still change their mind: confirming a rejected link merges.
    r = client.post(f"/api/v1/fault-links/{lid}/confirm", headers=disp.read)
    assert r.status_code == 200 and r.json()["state"] == "confirmed"
    assert flag(w, second["id"])["duplicate_of"] == first["id"]


def test_confirming_a_suggestion_into_a_group_names_the_primary(client, pg, superuser, people):
    w, disp = people["worker"], people["disp"]
    here = spot()
    first, second, third = file(w, here), file(w, here, dx=0.0001), file(w, here, dx=0.0002)
    assert link(disp, first["id"], second["id"]).status_code == 201
    lid = suggest(pg, superuser, third["id"], second["id"])
    assert lid
    assert client.post(f"/api/v1/fault-links/{lid}/confirm", headers=disp.read).status_code == 200
    t = flag(w, third["id"])
    assert (t["status"], t["duplicate_of"], t["group_id"]) == ("duplicate", first["id"], flag(w, first["id"])["group_id"])
    # Two faults already in one group aren't suggested to each other.
    assert suggest(pg, superuser, first["id"], third["id"], "related") is None


def test_a_related_link_moves_nothing_and_can_be_undone(client, people):
    w, disp = people["worker"], people["disp"]
    here = spot()
    a, b = file(w, here), file(w, here, hazard="tree_on_line", dx=0.002)
    r = link(disp, a["id"], b["id"], "related")
    assert r.status_code == 201 and r.json()["state"] == "confirmed"
    assert flag(w, a["id"])["status"] == flag(w, b["id"])["status"] == "reported"
    assert flag(w, a["id"])["group_id"] is None
    r = client.post(f"/api/v1/fault-links/{r.json()['id']}/reject", headers=disp.read)
    assert r.status_code == 200 and r.json()["state"] == "rejected"


def test_a_merged_duplicate_is_undone_by_splitting_the_group(client, people, superuser):
    w, disp = people["worker"], people["disp"]
    here = spot()
    first, second, third = file(w, here), file(w, here, dx=0.0001), file(w, here, dx=0.0002)
    # The second was being worked when it was found to be a duplicate: splitting puts it back there.
    r = client.post(f"/api/v1/hazard-flags/{second['id']}/transitions", headers={**w.read, "If-Match": '"1"'},
                    json={"to": "in_progress"})
    assert r.status_code == 200, r.text
    l2 = link(disp, first["id"], second["id"]).json()
    assert link(disp, first["id"], third["id"]).status_code == 201
    gid = flag(w, first["id"])["group_id"]
    r = client.post(f"/api/v1/fault-links/{l2['id']}/reject", headers=disp.read)
    assert (r.status_code, r.json()["code"]) == (409, "link_merged")

    r = client.post(f"/api/v1/fault-groups/{gid}/split", headers=disp.read, json={"flag_ids": [first["id"]]})
    assert r.status_code == 422      # the primary stays
    r = client.post(f"/api/v1/fault-groups/{gid}/split", headers=disp.read,
                    json={"flag_ids": [second["id"]], "note": "a second wire"})
    assert r.status_code == 200, r.text
    assert [m["id"] for m in r.json()["members"]] == [first["id"], third["id"]] and r.json()["dissolved_at"] is None
    s = flag(w, second["id"])
    assert (s["status"], s["duplicate_of"], s["group_id"]) == ("in_progress", None, None)
    assert s["history"][-1]["from"] == "duplicate" and s["history"][-1]["note"] == "a second wire"
    assert client.get(f"/api/v1/fault-links/{l2['id']}", headers=w.read).json()["state"] == "rejected"

    # Everyone out: the group is dissolved and the primary leaves it too.
    r = client.post(f"/api/v1/fault-groups/{gid}/split", headers=disp.read)
    assert r.status_code == 200 and r.json()["members"] == [] and r.json()["dissolved_at"]
    assert flag(w, first["id"])["group_id"] is None and flag(w, third["id"])["status"] == "reported"
    r = client.post(f"/api/v1/fault-groups/{gid}/split", headers=disp.read)
    assert (r.status_code, r.json()["code"]) == (409, "group_dissolved")
    events = {a for (a,) in superuser.execute(
        "SELECT action FROM app.audit_event WHERE subject IN (%s, %s)", (gid, second["id"])).fetchall()}
    assert {"fault_group.made", "fault_group.split", "fault.ungrouped", "fault.duplicate"} <= events


def test_faults_in_two_groups_or_closed_ones_are_not_merged(client, people):
    w, disp, boss = people["worker"], people["disp"], people["boss"]
    here = spot()
    f = [file(w, here, dx=i * 0.0001) for i in range(4)]
    assert link(disp, f[0]["id"], f[1]["id"]).status_code == 201
    assert link(disp, f[2]["id"], f[3]["id"]).status_code == 201
    r = link(disp, f[1]["id"], f[3]["id"])
    assert (r.status_code, r.json()["code"]) == (409, "different_groups")
    # The primary of a group with members can't itself become a duplicate.
    r = client.post(f"/api/v1/hazard-flags/{f[2]['id']}/transitions", headers={**w.read, "If-Match": '"1"'},
                    json={"to": "duplicate", "duplicate_of": f[0]["id"]})
    assert (r.status_code, r.json()["code"]) == (409, "group_primary")

    g, h = file(w, here, dx=0.01), file(w, here, dx=0.0101)
    for x in (g, h):
        r = client.post(f"/api/v1/hazard-flags/{x['id']}/transitions", headers={**boss.read, "If-Match": '"1"'},
                        json={"to": "cancelled"})
        assert r.status_code == 200, r.text
    r = link(disp, g["id"], h["id"])
    assert (r.status_code, r.json()["code"]) == (409, "invalid_transition")
    assert link(disp, g["id"], g["id"]).status_code == 422


def test_who_may_link(client, people):
    w, auditor = people["worker"], people["auditor"]
    here = spot()
    a, b = file(w, here), file(w, here, dx=0.0001)
    assert link(auditor, a["id"], b["id"]).status_code == 403
    assert client.get(f"/api/v1/hazard-flags/{a['id']}/links", headers=auditor.read).status_code == 200
    assert link(w, a["id"], b["id"], "related").status_code == 201      # field roles may
    assert client.get("/api/v1/fault-groups/grp_" + "0" * 32, headers=w.read).status_code == 404
    assert client.get("/api/v1/fault-links/lnk_" + "0" * 32, headers=w.read).status_code == 404


def test_a_fault_from_a_report_is_suggested_as_a_duplicate_of_the_nearest_open_one(client, pg, superuser, people):
    """T7.20 (links.suggest_duplicate): same type within the org's duplicate distance (150 ft), or any type
    while one is unclassified; never a closed fault, a far one or another type."""
    w, boss = people["worker"], people["boss"]
    here = spot()
    file(w, here)
    nearer = file(w, here, dx=0.0002)
    closed = file(w, here, dx=0.0003)
    assert client.post(f"/api/v1/hazard-flags/{closed['id']}/transitions", headers={**boss.read, "If-Match": '"1"'},
                       json={"to": "cancelled"}).status_code == 200
    file(w, here, hazard="tree_on_line", dx=0.00025)
    file(w, here, dx=0.001)                                         # ~250 ft: too far
    new = file(w, here, dx=0.00028)
    dup = lambda fid: in_org(pg, superuser, fid, lambda conn, org: links.suggest_duplicate(conn, org, fid))  # noqa: E731
    lid = dup(new["id"])
    got = client.get(f"/api/v1/fault-links/{lid}", headers=w.read).json()
    assert {got["a"], got["b"]} == {new["id"], nearer["id"]} and got["state"] == "suggested"
    assert got["reasons"][:2] == ["20 ft apart", "same hazard type: wire down"]
    assert dup(new["id"]) is None                                   # once per pair

    # An urgent report's fault is unclassified at first: any type near it is a candidate, at a lower score.
    lone = spot()
    tree = file(w, lone, hazard="tree_on_line")
    urgent = file(w, lone, hazard="unclassified_hazard", dx=0.0001)
    lid = dup(urgent["id"])
    got = client.get(f"/api/v1/fault-links/{lid}", headers=w.read).json()
    assert {got["a"], got["b"]} == {urgent["id"], tree["id"]} and got["reasons"][1] == "hazard type not yet known"
    assert got["score"] < 0.8
