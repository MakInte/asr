"""Storm drills (plan 6.8, X10, T6.38): a scripted exercise played through real phones.

A supervisor or admin posts a scenario (`schemas/drill-scenario.schema.json`) and a cast: which user plays
each part. The api makes an exercise storm event (`storm_event.exercise`), the scenario's crews with their
members and its patrol zones. Everything filed under that storm is exercise data: real KPIs, exports, OGC
and summaries leave it out, and the storm PDF carries a banner.

Each phone fetches its part's script (`GET /drills/{id}/script`): at what minute to say what, standing
where. Workers say it (or the phone plays the scenario's clip) and the reports go through the real pipeline.
Afterwards `GET /drills/{id}/result` matches each user's sessions, in order, to their part's calls, in
order, and says per call what the pipeline made of it against what the scenario expected. The result holds
no ids or times, so two runs of the same scenario can be compared: `result_sha256` is the SHA-256 of its
RFC 8785 bytes, and two dry runs are done when they give the same one.

Nobody in a crew of a real storm, or of a standing crew, can be cast: the drill's crews would take them out
of it (one crew at a time). A user plays one part.
"""

from __future__ import annotations

import hashlib
import json
import secrets
from typing import Annotated, Any, Literal
from uuid import UUID

from fastapi import APIRouter, Depends, Path, Request
from fastapi.responses import JSONResponse
from psycopg.types.json import Jsonb
from pydantic import Field, model_validator

from . import audit
from .access import allows, permit
from .db import Principal
from .digest import jcs
from .events import emit
from .faults import _Closed, parse
from .patrol import GEOM_SQL, polygons
from .problems import ApiError, not_found
from .sessions import read_json

router = APIRouter(tags=["operations"])

ID_RE = r"^drl_[0-9a-f]{20}$"
Label = Annotated[str, Field(pattern=r"^[a-z0-9][a-z0-9_-]{0,31}$")]
Lon = Annotated[float, Field(ge=-180, le=180)]
Lat = Annotated[float, Field(ge=-90, le=90)]
Severity = Literal["low", "medium", "high", "critical"]
EXPECT_KEYS = ("hazard", "severity", "asset_id", "fault", "candidates", "notify")


class Crew(_Closed):
    name: Annotated[str, Field(min_length=1, max_length=100)]
    members: Annotated[list[Label], Field(min_length=1, max_length=50)]
    lead: Label | None = None


class Zone(_Closed):
    name: Annotated[str, Field(min_length=1, max_length=100)]
    crew: str | None = None
    geometry: dict[str, Any]


class Expect(_Closed):
    hazard: str | None = None
    severity: Severity | None = None
    asset_id: str | None = None
    fault: bool | None = None
    #: T7.19: the parts the recommendation engine should rank first for this call's fault, best first (the
    #: ranking's head must be exactly these), and the parts it should suggest telling (exactly these).
    candidates: Annotated[list[Label], Field(min_length=1, max_length=20)] | None = None
    notify: Annotated[list[Label], Field(max_length=50)] | None = None


class Call(_Closed):
    id: Label
    part: Label
    at_s: Annotated[int, Field(ge=0, le=7 * 86400)]
    point: Annotated[tuple[Lon, Lat], Field()]
    say: Annotated[str, Field(min_length=1, max_length=2000)]
    clip: Annotated[str, Field(max_length=200)] | None = None
    expect: Expect = Expect()


class Scenario(_Closed):
    version: Literal[1]
    name: Annotated[str, Field(min_length=1, max_length=90)]
    synthetic: Literal[True] = True
    crews: Annotated[list[Crew], Field(max_length=50)] = []
    zones: Annotated[list[Zone], Field(max_length=200)] = []
    calls: Annotated[list[Call], Field(min_length=1, max_length=2000)]

    @model_validator(mode="after")
    def _consistent(self) -> Scenario:
        ids = [c.id for c in self.calls]
        if len(set(ids)) != len(ids):
            raise ValueError("call ids must be unique")
        names = [c.name for c in self.crews]
        if len(set(names)) != len(names):
            raise ValueError("crew names must be unique")
        if any(z.crew is not None and z.crew not in names for z in self.zones):
            raise ValueError("a zone names a crew the scenario doesn't have")
        if any(c.lead is not None and c.lead not in c.members for c in self.crews):
            raise ValueError("a crew's lead must be one of its members")
        seen: set[str] = set()
        for c in self.crews:
            if seen & set(c.members):
                raise ValueError("a part is in one crew at most")
            seen |= set(c.members)
        return self

    def parts(self) -> list[str]:
        return sorted({m for c in self.crews for m in c.members} | {c.part for c in self.calls})


class DrillBody(_Closed):
    scenario: dict[str, Any]
    cast: dict[str, UUID]


def new_id() -> str:
    return f"drl_{secrets.token_hex(10)}"


def render(r: dict[str, Any]) -> dict[str, Any]:
    sc = r["scenario"]
    return {"id": r["id"], "name": sc["name"], "storm_event_id": r["storm_event_id"], "storm_status": r["status"],
            "scenario_sha256": bytes(r["scenario_sha256"]).hex(), "cast": r["cast_users"],
            "calls": len(sc["calls"]), "created_by": str(r["created_by"]), "created_at": r["created_at"].isoformat()}


SELECT = """SELECT d.*, s.status, s.started_at, s.ended_at FROM app.drill d
            JOIN app.storm_event s ON s.id = d.storm_event_id"""


async def _one(conn, drill_id: str) -> dict[str, Any]:
    row = await (await conn.execute(f"{SELECT} WHERE d.id = %s", (drill_id,))).fetchone()
    if row is None:
        raise not_found("no such drill")
    return row


@router.post("/drills", operation_id="createDrill")
async def create_drill(request: Request, p: Principal = Depends(permit("drill.manage"))):
    body: DrillBody = parse(DrillBody, await read_json(request, 1024 * 1024))
    sc: Scenario = parse(Scenario, body.scenario)
    parts = sc.parts()
    if sorted(body.cast) != parts:
        raise ApiError(422, "cast_mismatch", f"cast exactly the scenario's parts: {', '.join(parts)}")
    users = [str(u) for u in body.cast.values()]
    if len(set(users)) != len(users):
        raise ApiError(422, "cast_mismatch", "one user plays one part")
    zones = [(z, polygons(z.geometry)) for z in sc.zones]
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        known = {str(r["id"]) for r in await (await conn.execute(
            "SELECT id FROM app.app_user WHERE id = ANY(%s::uuid[]) AND status = 'active'", (users,))).fetchall()}
        if missing := [part for part, u in body.cast.items() if str(u) not in known]:
            raise ApiError(422, "cast_mismatch", f"no such active user for: {', '.join(sorted(missing))}")
        busy = await (await conn.execute(
            """SELECT m.user_id FROM app.crew_member m JOIN app.crew c ON c.id = m.crew_id
               LEFT JOIN app.storm_event s ON s.id = c.storm_event_id
               WHERE m.left_at IS NULL AND m.user_id = ANY(%s::uuid[]) AND s.exercise IS NOT TRUE""",
            (users,))).fetchall()
        if busy:
            parts_busy = sorted(part for part, u in body.cast.items() if u in {b["user_id"] for b in busy})
            raise ApiError(409, "in_real_crew", f"in a real crew now, so not cast: {', '.join(parts_busy)}")
        storm = (await (await conn.execute(
            "INSERT INTO app.storm_event (org_id, name, exercise, created_by) VALUES (%s, %s, true, %s) RETURNING id",
            (p.org_id, f"DRILL: {sc.name}", p.user_id))).fetchone())["id"]
        crews: dict[str, str] = {}
        for c in sc.crews:
            crews[c.name] = (await (await conn.execute(
                "INSERT INTO app.crew (org_id, name, storm_event_id) VALUES (%s, %s, %s) RETURNING id",
                (p.org_id, c.name, storm))).fetchone())["id"]
            for m in c.members:
                uid = body.cast[m]
                await conn.execute("UPDATE app.crew_member SET left_at = now() WHERE user_id = %s AND left_at IS NULL",
                                   (uid,))
                await conn.execute(
                    "INSERT INTO app.crew_member (org_id, crew_id, user_id, lead) VALUES (%s, %s, %s, %s)",
                    (p.org_id, crews[c.name], uid, m == c.lead))
        for z, geo in zones:
            await conn.execute(
                f"""INSERT INTO app.patrol_zone (org_id, storm_event_id, name, geom, crew_id, status, created_by)
                    VALUES (%s, %s, %s, {GEOM_SQL}, %s, %s, %s)""",
                (p.org_id, storm, z.name, geo, crews.get(z.crew or ""), "assigned" if z.crew else "open",
                 p.user_id))
        canonical = sc.model_dump(mode="json")
        digest = hashlib.sha256(jcs(canonical)).digest()
        cast = {k: str(v) for k, v in sorted(body.cast.items())}
        did = new_id()
        await conn.execute(
            """INSERT INTO app.drill (org_id, id, storm_event_id, scenario, scenario_sha256, cast_users, created_by)
               VALUES (%s, %s, %s, %s, %s, %s, %s)""",
            (p.org_id, did, storm, Jsonb(canonical), digest, Jsonb(cast), p.user_id))
        await audit.record(conn, p.org_id, str(p.user_id), "drill.created", did,
                           {"storm_event_id": storm, "scenario_sha256": digest.hex(), "cast": cast,
                            "crews": len(crews), "zones": len(zones), "calls": len(sc.calls)},
                           request.state.request_id)
        for uid in users:
            await emit(conn, p.org_id, "device", "work_order", user_id=uid)
        await emit(conn, p.org_id, "dashboard", "work_order")
        row = await _one(conn, did)
    return JSONResponse(render(row), status_code=201)


@router.get("/drills", operation_id="listDrills")
async def list_drills(request: Request, p: Principal = Depends(permit("storm.read"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(f"{SELECT} ORDER BY d.created_at DESC, d.id LIMIT 200")).fetchall()
    return {"drills": [render(r) for r in rows]}


@router.get("/drills/{drill_id}", operation_id="getDrill")
async def get_drill(drill_id: Annotated[str, Path(pattern=ID_RE)], request: Request,
                    p: Principal = Depends(permit("storm.read"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        return render(await _one(conn, drill_id))


@router.get("/drills/{drill_id}/script", operation_id="getDrillScript")
async def get_script(drill_id: Annotated[str, Path(pattern=ID_RE)], request: Request,
                     p: Principal = Depends(permit("storm.read"))):
    """The caller's part (a manager gets every part), in the order to play it."""
    everyone = allows(p.roles, "drill.manage", request.state.access.work_functions)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        d = await _one(conn, drill_id)
    mine = {part for part, u in d["cast_users"].items() if u == str(p.user_id)}
    sc = d["scenario"]
    steps = [{"call_id": c["id"], "part": c["part"], "at_s": c["at_s"], "point": c["point"], "say": c["say"],
              "clip": c.get("clip")}
             for c in sorted(sc["calls"], key=lambda c: (c["at_s"], c["id"])) if everyone or c["part"] in mine]
    crew = next((c["name"] for c in sc.get("crews", []) for m in c["members"] if m in mine), None)
    return {"drill_id": d["id"], "storm_event_id": d["storm_event_id"], "exercise": True,
            "storm_status": d["status"], "parts": sorted(mine), "crew": crew, "steps": steps}


async def result(conn, d: dict[str, Any]) -> dict[str, Any]:
    """Per call, what the pipeline made of it; matched to each part's sessions in order. No ids or times."""
    sc = d["scenario"]
    calls_by_part: dict[str, list[dict]] = {}
    for c in sorted(sc["calls"], key=lambda c: (c["at_s"], c["id"])):
        calls_by_part.setdefault(c["part"], []).append(c)
    out: dict[str, dict[str, Any]] = {}
    extra = 0
    parts_of = {u: part for part, u in d["cast_users"].items()}
    for part, calls in sorted(calls_by_part.items()):
        sessions = await (await conn.execute(
            """SELECT s.id FROM app.session s
               WHERE s.user_id = %s AND s.created_at >= %s AND (%s::timestamptz IS NULL OR s.created_at <= %s)
                 AND s.state NOT IN ('abandoned', 'purged')
               ORDER BY s.created_at, s.id""",
            (d["cast_users"][part], d["created_at"], d["ended_at"], d["ended_at"]))).fetchall()
        extra += max(0, len(sessions) - len(calls))
        for i, c in enumerate(calls):
            got: dict[str, Any] = {"session": "missing"}
            if i < len(sessions):
                got = await _outcome(conn, sessions[i]["id"], d["storm_event_id"], parts_of)
            want = {k: v for k, v in (c.get("expect") or {}).items() if v is not None}
            checks = {k: _matches(k, got.get(k), v) for k, v in sorted(want.items())}
            out[c["id"]] = {"part": part, "got": got, "expect": want, "checks": checks,
                            "ok": bool(checks) and all(checks.values()) if want else got.get("session") != "missing"}
    calls = [{"call_id": k, **v} for k, v in sorted(out.items())]
    totals = {"calls": len(calls), "played": sum(c["got"]["session"] != "missing" for c in calls),
              "reports": sum(c["got"].get("report") is True for c in calls),
              "faults": sum(c["got"].get("fault") is True for c in calls),
              "ok": sum(c["ok"] for c in calls), "extra_sessions": extra}
    body = {"scenario_sha256": bytes(d["scenario_sha256"]).hex(), "calls": calls, "totals": totals}
    return {**body, "result_sha256": hashlib.sha256(jcs(body)).hexdigest()}


def _matches(key: str, got: Any, want: Any) -> bool:
    if key == "candidates":   # the ranking's head, in order
        return isinstance(got, list) and got[:len(want)] == want
    if key == "notify":       # the same people, in any order
        return isinstance(got, list) and sorted(got) == sorted(want)
    return got == want


async def _suggested(conn, kind: str, subject: str, parts_of: dict[str, str]) -> list[str] | None:
    """The parts in the first recommendation kept for [subject] (the one made when the fault was filed, if
    any); a user outside the cast is `other`. None when there is none. Equal scores go by part, since the engine
    breaks those ties by display name and a drill's cast is new people each run."""
    rec = await (await conn.execute(
        """SELECT body FROM app.recommendation WHERE kind = %s AND subject_id = %s
           ORDER BY created_by IS NOT NULL, created_at, id LIMIT 1""", (kind, subject))).fetchone()
    if rec is None:
        return None
    people = rec["body"].get("candidates" if kind == "candidates" else "recipients") or []
    named = [(x.get("score", 0), parts_of.get(x["user_id"], "other")) for x in people]
    return [part for _, part in (sorted(named) if kind == "candidates" else named)]


async def _outcome(conn, sid: str, storm_id: str, parts_of: dict[str, str]) -> dict[str, Any]:
    s = await (await conn.execute("SELECT state, outcome FROM app.session WHERE id = %s", (sid,))).fetchone()
    rep = await (await conn.execute(
        """SELECT id, severity, body->'fields'->>'hazard' AS hazard, body->'fields'->>'asset_id' AS asset_id
           FROM app.report WHERE session_id = %s ORDER BY ord, id LIMIT 1""", (sid,))).fetchone()
    got: dict[str, Any] = {"session": str(s["state"]), "outcome": s["outcome"], "report": rep is not None}
    if rep is None:
        return got
    got.update(hazard=rep["hazard"], severity=rep["severity"], asset_id=rep["asset_id"])
    flag = await (await conn.execute(
        "SELECT id, hazard_type, severity, storm_event_id FROM app.hazard_flag WHERE report_id = %s ORDER BY created_at "
        "LIMIT 1", (rep["id"],))).fetchone()
    got["fault"] = flag is not None
    if flag is not None:
        got.update(fault_hazard=flag["hazard_type"], fault_severity=flag["severity"],
                   fault_in_drill=flag["storm_event_id"] == storm_id)
        if (cands := await _suggested(conn, "candidates", flag["id"], parts_of)) is not None:
            got["candidates"] = cands
        if (told := await _suggested(conn, "notify", rep["id"], parts_of)) is not None:
            got["notify"] = sorted(told)
    return got


@router.get("/drills/{drill_id}/result", operation_id="getDrillResult")
async def get_result(drill_id: Annotated[str, Path(pattern=ID_RE)], request: Request,
                     p: Principal = Depends(permit("drill.manage"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        d = await _one(conn, drill_id)
        return {"drill_id": d["id"], "storm_status": d["status"], **await result(conn, d)}


def load_scenario(path: str) -> dict[str, Any]:
    """A scenario file, checked (for the CLI and tests)."""
    with open(path, encoding="utf-8") as f:
        raw = json.load(f)
    Scenario.model_validate(raw)
    return raw
