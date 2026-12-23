"""Fault links and groups (Rscribe plan T7.21; migration 0044), following Oracle NMS grouping.

* A **link** pairs two faults: `duplicate` (one hazard reported twice) or `related` (worth seeing together).
  The system only ever *suggests* one (`suggest`, from T7.20 and T7.22); a person confirms or rejects it,
  or makes one by hand, which is confirmed at once. A pair is stored once per kind, so a rejected
  suggestion is remembered and the pair is never suggested again.
* Confirming a **duplicate** merges the two into a **group** with one primary. The other fault moves to the
  `duplicate` status with `duplicate_of` = the primary, through the same move as `POST
  /hazard-flags/{fid}/transitions` (and that route's `to: duplicate` does this too). Each fault keeps its
  own id, report and evidence. When one of the two is already in a group, the other joins that group; two
  faults in different groups are not merged (split one first).
* A **related** link merges nothing; both keep their status.
* **Splitting** a group takes members out: each goes back to the status it had before it was marked a
  duplicate, and its duplicate links become `rejected`. A group left with only its primary is dissolved.
* Groups made or confirmed by a person are `confirmed` and are never regrouped automatically; `auto` is
  for groups the system makes itself (not built: T7.22 only suggests).

Who may: anyone who reads faults reads links; `fault.link` (field roles, dispatchers, supervisors, admins)
makes, confirms and rejects links and splits groups. Faults outside a restricted user's territories, and
so the links to them, stay invisible (RLS on `hazard_flag`).
"""

from __future__ import annotations

from typing import Annotated, Any, Literal

from fastapi import APIRouter, Depends, Path, Query, Request
from pydantic import Field

from . import audit, feed
from .access import permit
from .auth import READ
from .db import Database, Principal
from .deps import db, require
from .events import emit_both
from .faults import FID_RE, Fid, _Closed, allowed, apply_move, digest, load, parse, render
from .problems import ApiError, not_found
from .sessions import iso, read_json

router = APIRouter(tags=["faults"])

LID_RE = r"^lnk_[0-9a-f]{32}$"
GID_RE = r"^grp_[0-9a-f]{32}$"
LinkId = Annotated[str, Path(pattern=LID_RE)]
GroupId = Annotated[str, Path(pattern=GID_RE)]
Kind = Literal["duplicate", "related"]
NO_GROUP = ("cancelled", "duplicate")   # a primary can't be either

LINK_COLUMNS = """l.id, l.a, l.b, l.kind, l.state, l.score, l.reasons, l.note, l.created_by, l.created_at,
                  l.decided_by, l.decided_at"""
# Both faults must be visible to the caller (RLS on hazard_flag).
VISIBLE = "JOIN app.hazard_flag fa ON fa.id = l.a JOIN app.hazard_flag fb ON fb.id = l.b"


class LinkBody(_Closed):
    a: Annotated[str, Field(pattern=FID_RE)]
    b: Annotated[str, Field(pattern=FID_RE)]
    kind: Kind
    note: Annotated[str, Field(max_length=500)] | None = None


class DecideBody(_Closed):
    note: Annotated[str, Field(max_length=500)] | None = None


class SplitBody(_Closed):
    flag_ids: Annotated[list[Annotated[str, Field(pattern=FID_RE)]], Field(min_length=1, max_length=100)] | None = None
    note: Annotated[str, Field(max_length=500)] | None = None


def pair(x: str, y: str) -> tuple[str, str]:
    return (x, y) if x < y else (y, x)


def render_link(row: dict[str, Any], me: str | None = None) -> dict[str, Any]:
    out = {"id": row["id"], "a": row["a"], "b": row["b"], "kind": row["kind"], "state": row["state"],
           "score": row["score"], "reasons": row["reasons"], "note": row["note"],
           "created_by": str(row["created_by"]) if row["created_by"] else None,
           "created_at": iso(row["created_at"]),
           "decided_by": str(row["decided_by"]) if row["decided_by"] else None,
           "decided_at": iso(row["decided_at"]) if row["decided_at"] else None}
    if me is not None:
        out["other"] = row["b"] if row["a"] == me else row["a"]
    return out


async def load_link(conn, lid: str, lock: bool = False) -> dict[str, Any]:
    row = await (await conn.execute(f"SELECT {LINK_COLUMNS} FROM app.fault_link l {VISIBLE} WHERE l.id = %s"
                                    + (" FOR UPDATE OF l" if lock else ""), (lid,))).fetchone()
    if row is None:
        raise not_found("no such fault link")
    return row


async def group_of(conn, gid: str) -> dict[str, Any] | None:
    return await (await conn.execute(
        """SELECT id, primary_flag_id, state, created_by, confirmed_by, confirmed_at, created_at, dissolved_at
           FROM app.fault_group WHERE id = %s""", (gid,))).fetchone()


async def render_group(conn, g: dict[str, Any], me: Any) -> dict[str, Any]:
    from .faults import COLUMNS

    members = await (await conn.execute(
        f"""SELECT {COLUMNS} FROM app.hazard_flag WHERE group_id = %s
            ORDER BY id = %s DESC, created_at, id""", (g["id"], g["primary_flag_id"]))).fetchall()
    return {"id": g["id"], "primary_flag_id": g["primary_flag_id"], "state": g["state"],
            "created_by": str(g["created_by"]) if g["created_by"] else None,
            "confirmed_by": str(g["confirmed_by"]) if g["confirmed_by"] else None,
            "confirmed_at": iso(g["confirmed_at"]) if g["confirmed_at"] else None,
            "created_at": iso(g["created_at"]),
            "dissolved_at": iso(g["dissolved_at"]) if g["dissolved_at"] else None,
            "members": [render(m, me) for m in members]}


# ---- suggestions (the system) ------------------------------------------------------------------


async def suggest(conn, org_id: Any, x: str, y: str, kind: str, *, score: float | None,
                  reasons: list[str], created_by: Any = None) -> str | None:
    """A suggested link between faults [x] and [y], with a `link_suggested` feed item; None when the pair
    already has a link of this kind (suggested, confirmed or rejected: a rejection is remembered) or the two
    are already in one group."""
    if x == y:
        return None
    a, b = pair(x, y)
    same = await (await conn.execute(
        """SELECT 1 FROM app.hazard_flag fa JOIN app.hazard_flag fb ON fb.id = %s
           WHERE fa.id = %s AND fa.group_id IS NOT NULL AND fa.group_id = fb.group_id""", (b, a))).fetchone()
    if same is not None:
        return None
    row = await (await conn.execute(
        """INSERT INTO app.fault_link (org_id, a, b, kind, state, score, reasons, created_by)
           VALUES (%s, %s, %s, %s, 'suggested', %s, %s, %s)
           ON CONFLICT (org_id, a, b, kind) DO NOTHING RETURNING id""",
        (org_id, a, b, kind, score, _json(reasons), created_by))).fetchone()
    if row is None:
        return None
    await audit.record(conn, org_id, str(created_by) if created_by else "system:links", "fault_link.suggested", row["id"],
                       {"a": a, "b": b, "kind": kind, "score": score}, "")
    await feed.link_suggested(conn, org_id, row["id"])
    return row["id"]


async def suggest_duplicate(conn, org_id: Any, flag_id: str) -> str | None:
    """T7.20: a fault filed from a report (the pipeline, the urgent fast path, a confirmed hazard report) skips
    the `duplicate_distance_ft` check a person filing by hand gets, because a hazard must never wait. It is
    still filed; this then suggests a `duplicate` link to the nearest open fault within that distance of the
    same hazard type, or of any type while either is still unclassified. Called again once the fast path's
    fault is classified or moved. None when there is nothing near or the pair was already linked."""
    from .config import layers_for, merge as merged
    from .faults import FT, OPEN
    from .fastpath import UNCLASSIFIED

    me = await (await conn.execute("SELECT id, hazard_type, status, group_id FROM app.hazard_flag WHERE id = %s",
                                   (flag_id,))).fetchone()
    if me is None or me["status"] not in OPEN:
        return None
    dup_m = merged(await layers_for(conn, org_id)).settings["duplicate_distance_ft"] * FT
    near = await (await conn.execute(
        """SELECT f.id, f.hazard_type, ST_Distance(f.geom, m.geom) AS distance_m,
                  abs(extract(epoch FROM f.created_at - m.created_at)) AS apart_s
           FROM app.hazard_flag f, app.hazard_flag m
           WHERE m.id = %s AND f.id <> m.id AND f.status = ANY(%s) AND ST_DWithin(f.geom, m.geom, %s)
             AND (f.hazard_type = m.hazard_type OR %s IN (f.hazard_type, m.hazard_type))
             AND (m.group_id IS NULL OR f.group_id IS DISTINCT FROM m.group_id)
           ORDER BY distance_m, f.created_at, f.id LIMIT 1""",
        (flag_id, list(OPEN), dup_m, UNCLASSIFIED))).fetchone()
    if near is None:
        return None
    ft = round(float(near["distance_m"]) / FT)
    same = near["hazard_type"] == me["hazard_type"] and me["hazard_type"] != UNCLASSIFIED
    # Closer is likelier: 1.0 on the spot, 0.5 at the org's distance; a type not yet known counts for less.
    score = round((1 - float(near["distance_m"]) / (2 * dup_m)) * (1.0 if same else 0.8), 2)
    minutes = int(float(near["apart_s"]) // 60)
    reasons = [f"{ft} ft apart",
               f"same hazard type: {me['hazard_type'].replace('_', ' ')}" if same else "hazard type not yet known",
               f"filed {minutes} min apart" if minutes else "filed within a minute of each other"]
    return await suggest(conn, org_id, flag_id, near["id"], "duplicate", score=score, reasons=reasons)


def _json(v: Any) -> str:
    import json

    return json.dumps(v)


# ---- merging -----------------------------------------------------------------------------------


async def _decide(conn, p: Principal, link_id: str, state: str, note: str | None) -> None:
    await conn.execute(
        """UPDATE app.fault_link SET state = %s, decided_by = %s, decided_at = now(), note = coalesce(%s, note)
           WHERE id = %s""", (state, p.user_id, note, link_id))


async def _upsert_confirmed(conn, p: Principal, x: str, y: str, kind: str, note: str | None) -> tuple[str, bool]:
    """The confirmed link between [x] and [y]: (id, whether it was confirmed just now)."""
    a, b = pair(x, y)
    row = await (await conn.execute(
        "SELECT id, state FROM app.fault_link WHERE a = %s AND b = %s AND kind = %s FOR UPDATE", (a, b, kind))).fetchone()
    if row is None:
        made = await (await conn.execute(
            """INSERT INTO app.fault_link (org_id, a, b, kind, state, created_by, decided_by, decided_at, note)
               VALUES (%s, %s, %s, %s, 'confirmed', %s, %s, now(), %s) RETURNING id""",
            (p.org_id, a, b, kind, p.user_id, p.user_id, note))).fetchone()
        return made["id"], True
    if row["state"] == "confirmed":
        return row["id"], False
    await _decide(conn, p, row["id"], "confirmed", note)
    return row["id"], True


async def _group_for(conn, p: Principal, primary: dict[str, Any], request_id: str) -> str:
    """The live group [primary] leads, made (confirmed by [p]) if it has none; a person adding to an `auto`
    group confirms it."""
    if primary["group_id"]:
        g = await group_of(conn, primary["group_id"])
        if g["state"] == "auto":
            await conn.execute("UPDATE app.fault_group SET state = 'confirmed', confirmed_by = %s, confirmed_at = now() "
                               "WHERE id = %s", (p.user_id, g["id"]))
        return g["id"]
    g = await (await conn.execute(
        """INSERT INTO app.fault_group (org_id, primary_flag_id, state, created_by, confirmed_by, confirmed_at)
           VALUES (%s, %s, 'confirmed', %s, %s, now()) RETURNING id""",
        (p.org_id, primary["id"], p.user_id, p.user_id))).fetchone()
    await conn.execute("UPDATE app.hazard_flag SET group_id = %s WHERE id = %s", (g["id"], primary["id"]))
    await audit.record(conn, p.org_id, str(p.user_id), "fault_group.made", g["id"],
                       {"primary_flag_id": primary["id"]}, request_id)
    return g["id"]


async def _join(conn, p: Principal, member: dict[str, Any], primary: dict[str, Any], *, note: str | None,
                point=(None, None), key: str | None = None, sha: bytes, request_id: str) -> None:
    """[member] becomes a duplicate in [primary]'s group (both locked and checked)."""
    if member["group_id"] and member["status"] != "duplicate":
        others = await (await conn.execute(
            "SELECT count(*) AS n FROM app.hazard_flag WHERE group_id = %s AND id <> %s",
            (member["group_id"], member["id"]))).fetchone()
        if others["n"]:
            raise ApiError(409, "group_primary", "this fault leads a group of duplicates; split that group first")
        await conn.execute("UPDATE app.fault_group SET dissolved_at = now() WHERE id = %s", (member["group_id"],))
    gid = await _group_for(conn, p, primary, request_id)
    await apply_move(conn, p, member, "duplicate", {"duplicate_of": primary["id"], "group_id": gid}, note=note,
                     point=point, key=key, sha=sha, request_id=request_id,
                     what=f"marked a duplicate of {primary['id']}")


async def _primary_of(conn, row: dict[str, Any]) -> dict[str, Any] | None:
    """The primary of [row]'s live group, locked; None when it is in none."""
    if not row["group_id"]:
        return None
    g = await group_of(conn, row["group_id"])
    if g is None or g["dissolved_at"] is not None:
        return None
    return row if g["primary_flag_id"] == row["id"] else await load(conn, g["primary_flag_id"], lock=True)


async def mark_duplicate(conn, p: Principal, row: dict[str, Any], target_id: str | None, *, note: str | None,
                         point=(None, None), key: str | None, sha: bytes, request_id: str) -> None:
    """`POST /hazard-flags/{fid}/transitions` with `to: duplicate` (already allowed for [p]): fault [row]
    joins [target_id]'s group, and a confirmed duplicate link records it."""
    if target_id == row["id"]:
        raise ApiError(409, "invalid_transition", "a fault can't duplicate itself")
    target = await (await conn.execute(
        "SELECT id, status, group_id FROM app.hazard_flag WHERE id = %s", (target_id,))).fetchone()
    if target is None:
        raise not_found("no such fault to be a duplicate of")
    if target["status"] in NO_GROUP:
        raise ApiError(409, "invalid_transition", "the other fault is cancelled or itself a duplicate")
    target = await load(conn, target_id, lock=True)
    primary = await _primary_of(conn, target) or target
    if primary["id"] == row["id"]:
        raise ApiError(409, "invalid_transition", "the other fault is already a duplicate in this fault's group")
    await _upsert_confirmed(conn, p, row["id"], target_id, "duplicate", note)
    await _join(conn, p, row, primary, note=note, point=point, key=key, sha=sha, request_id=request_id)


async def merge(conn, p: Principal, a: str, b: str, *, note: str | None, sha: bytes, request_id: str) -> None:
    """Confirming a duplicate link between [a] and [b]: one joins the other's group. With neither grouped,
    the earlier-filed fault leads unless only the later can."""
    fa, fb = [await load(conn, x, lock=True) for x in sorted((a, b))]
    pa, pb = await _primary_of(conn, fa), await _primary_of(conn, fb)
    if pa and pb:
        if pa["id"] != pb["id"]:
            raise ApiError(409, "different_groups", "the two faults are in different groups; split one first")
        return
    if pa or pb:
        primary, member = (pa, fb) if pa else (pb, fa)
        choices = [(member, primary)]
    else:
        early, late = sorted((fa, fb), key=lambda f: (f["created_at"], f["id"]))
        choices = [(late, early), (early, late)]
    for member, primary in choices:
        if allowed(member["status"], "duplicate") and primary["status"] not in NO_GROUP:
            await _join(conn, p, member, primary, note=note, sha=sha, request_id=request_id)
            return
    raise ApiError(409, "invalid_transition",
                   f"a {fa['status']} fault and a {fb['status']} fault can't be grouped as duplicates")


# ---- routes ------------------------------------------------------------------------------------


@router.get("/hazard-flags/{fid}/links", operation_id="listFaultLinks")
async def list_fault_links(fid: Fid, request: Request,
                           state: Annotated[Literal["suggested", "confirmed", "rejected"] | None, Query()] = None,
                           p: Principal = Depends(require(READ)), database: Database = Depends(db)):
    async with database.as_principal(p, request.state.request_id) as conn:
        flag = await load(conn, fid)
        rows = await (await conn.execute(
            f"""SELECT {LINK_COLUMNS} FROM app.fault_link l {VISIBLE}
                WHERE (l.a = %s OR l.b = %s) AND (%s::text IS NULL OR l.state = %s)
                ORDER BY l.created_at DESC, l.id""", (fid, fid, state, state))).fetchall()
        g = await group_of(conn, flag["group_id"]) if flag["group_id"] else None
        group = await render_group(conn, g, p.user_id) if g else None
    return {"flag_id": fid, "group": group, "links": [render_link(r, fid) for r in rows]}


@router.get("/fault-links/{link_id}", operation_id="getFaultLink")
async def get_fault_link(link_id: LinkId, request: Request, p: Principal = Depends(require(READ)),
                         database: Database = Depends(db)):
    async with database.as_principal(p, request.state.request_id) as conn:
        return render_link(await load_link(conn, link_id))


@router.post("/fault-links", operation_id="createFaultLink")
async def create_fault_link(request: Request, p: Principal = Depends(permit("fault.link")),
                            database: Database = Depends(db)):
    from fastapi.responses import JSONResponse

    raw = await read_json(request, 8 * 1024)
    body: LinkBody = parse(LinkBody, raw)
    if body.a == body.b:
        raise ApiError(422, "schema_invalid_fields", "a fault can't be linked to itself",
                       errors=[{"pointer": "/b", "message": "must differ from a"}])
    async with database.as_principal(p, request.state.request_id) as conn:
        for x in sorted((body.a, body.b)):
            await load(conn, x)
        link_id, new = await _upsert_confirmed(conn, p, body.a, body.b, body.kind, body.note)
        if body.kind == "duplicate" and new:
            await merge(conn, p, body.a, body.b, note=body.note, sha=digest("link", raw),
                        request_id=request.state.request_id)
        if new:
            await audit.record(conn, p.org_id, str(p.user_id), "fault_link.confirmed", link_id,
                               {"kind": body.kind, "by_hand": True}, request.state.request_id)
            await emit_both(conn, p.org_id, "hazard_flag")
        out = render_link(await load_link(conn, link_id))
    return JSONResponse(out, status_code=201 if new else 200)


@router.post("/fault-links/{link_id}/confirm", operation_id="confirmFaultLink")
async def confirm_fault_link(link_id: LinkId, request: Request, p: Principal = Depends(permit("fault.link")),
                             database: Database = Depends(db)):
    raw = await read_json(request, 4 * 1024) if await request.body() else {}
    body: DecideBody = parse(DecideBody, raw)
    async with database.as_principal(p, request.state.request_id) as conn:
        link = await load_link(conn, link_id, lock=True)
        if link["state"] != "confirmed":
            await _decide(conn, p, link_id, "confirmed", body.note)
            if link["kind"] == "duplicate":
                await merge(conn, p, link["a"], link["b"], note=body.note, sha=digest("confirm", {"link": link_id}),
                            request_id=request.state.request_id)
            await audit.record(conn, p.org_id, str(p.user_id), "fault_link.confirmed", link_id,
                               {"kind": link["kind"], "from": link["state"]}, request.state.request_id)
            await emit_both(conn, p.org_id, "hazard_flag")
        return render_link(await load_link(conn, link_id))


@router.post("/fault-links/{link_id}/reject", operation_id="rejectFaultLink")
async def reject_fault_link(link_id: LinkId, request: Request, p: Principal = Depends(permit("fault.link")),
                            database: Database = Depends(db)):
    raw = await read_json(request, 4 * 1024) if await request.body() else {}
    body: DecideBody = parse(DecideBody, raw)
    async with database.as_principal(p, request.state.request_id) as conn:
        link = await load_link(conn, link_id, lock=True)
        if link["state"] == "confirmed" and link["kind"] == "duplicate":
            raise ApiError(409, "link_merged", "these faults are grouped; split the group to undo it")
        if link["state"] != "rejected":
            await _decide(conn, p, link_id, "rejected", body.note)
            await audit.record(conn, p.org_id, str(p.user_id), "fault_link.rejected", link_id,
                               {"kind": link["kind"], "from": link["state"]}, request.state.request_id)
        return render_link(await load_link(conn, link_id))


@router.get("/fault-groups/{group_id}", operation_id="getFaultGroup")
async def get_fault_group(group_id: GroupId, request: Request, p: Principal = Depends(require(READ)),
                          database: Database = Depends(db)):
    async with database.as_principal(p, request.state.request_id) as conn:
        g = await group_of(conn, group_id)
        if g is None or await (await conn.execute("SELECT 1 FROM app.hazard_flag WHERE id = %s",
                                                  (g["primary_flag_id"],))).fetchone() is None:
            raise not_found("no such fault group")
        out = await render_group(conn, g, p.user_id)
        links = await (await conn.execute(
            f"""SELECT {LINK_COLUMNS} FROM app.fault_link l {VISIBLE}
                WHERE fa.group_id = %s AND fb.group_id = %s ORDER BY l.created_at, l.id""", (group_id, group_id))).fetchall()
    return {**out, "links": [render_link(r) for r in links]}


@router.post("/fault-groups/{group_id}/split", operation_id="splitFaultGroup")
async def split_fault_group(group_id: GroupId, request: Request, p: Principal = Depends(permit("fault.link")),
                            database: Database = Depends(db)):
    raw = await read_json(request, 16 * 1024) if await request.body() else {}
    body: SplitBody = parse(SplitBody, raw)
    sha = digest("split", {"group": group_id, **raw})
    async with database.as_principal(p, request.state.request_id) as conn:
        g = await (await conn.execute("SELECT id, primary_flag_id, dissolved_at FROM app.fault_group WHERE id = %s "
                                      "FOR UPDATE", (group_id,))).fetchone()
        if g is None:
            raise not_found("no such fault group")
        if g["dissolved_at"] is not None:
            raise ApiError(409, "group_dissolved", "this group was already split up")
        members = [r["id"] for r in await (await conn.execute(
            "SELECT id FROM app.hazard_flag WHERE group_id = %s AND id <> %s ORDER BY id",
            (group_id, g["primary_flag_id"]))).fetchall()]
        out = body.flag_ids or members
        if g["primary_flag_id"] in out:
            raise ApiError(422, "schema_invalid_fields", "the primary stays; take every member out to dissolve the group",
                           errors=[{"pointer": "/flag_ids", "message": "names the primary"}])
        if strays := sorted(set(out) - set(members)):
            raise ApiError(422, "schema_invalid_fields", f"not in this group: {', '.join(strays)}",
                           errors=[{"pointer": "/flag_ids", "message": "not a member"}])
        for fid in sorted(set(out)):
            row = await load(conn, fid, lock=True)
            before = await (await conn.execute(
                """SELECT from_status FROM app.hazard_flag_revision WHERE flag_id = %s AND to_status = 'duplicate'
                   ORDER BY version DESC LIMIT 1""", (fid,))).fetchone()
            back = before["from_status"] if before and before["from_status"] else "reported"
            await apply_move(conn, p, row, back, {"duplicate_of": None, "group_id": None}, note=body.note, sha=sha,
                             request_id=request.state.request_id, action="fault.ungrouped",
                             what=f"taken out of its group, back to {back.replace('_', ' ')}")
            await conn.execute(
                """UPDATE app.fault_link l SET state = 'rejected', decided_by = %s, decided_at = now()
                   FROM app.hazard_flag o
                   WHERE l.kind = 'duplicate' AND l.state = 'confirmed' AND o.group_id = %s
                     AND ((l.a = %s AND l.b = o.id) OR (l.b = %s AND l.a = o.id))""",
                (p.user_id, group_id, fid, fid))
        left = members if not body.flag_ids else sorted(set(members) - set(out))
        dissolved = not [m for m in left if m not in out]
        if dissolved:
            await conn.execute("UPDATE app.fault_group SET dissolved_at = now() WHERE id = %s", (group_id,))
            await conn.execute("UPDATE app.hazard_flag SET group_id = NULL WHERE id = %s", (g["primary_flag_id"],))
        await audit.record(conn, p.org_id, str(p.user_id), "fault_group.split", group_id,
                           {"taken_out": sorted(set(out)), "dissolved": dissolved}, request.state.request_id)
        await emit_both(conn, p.org_id, "hazard_flag")
        g = await group_of(conn, group_id)
        return await render_group(conn, g, p.user_id)
