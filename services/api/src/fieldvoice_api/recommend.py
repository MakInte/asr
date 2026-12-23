"""Dispatch recommendations (Rscribe plan T7.19): who could take a fault, and who should hear about a report.

Both are suggestions to a dispatcher. Nothing here sends anything: a dispatcher picks and sends through
dispatch messages (T7.16), naming the suggestion in `source_recommendation_id`.

**Candidates** (`GET /hazard-flags/{id}/candidates`). Scouters on shift and free to go, best first. The score
is in minutes, lower is better:

* the drive: the road ETA from the routing service (T7.18; one many-to-one table call), or a straight-line
  estimate when it is down or the scouter is off the road graph (`approximate`);
* the work: `available` adds nothing, `reporting`/`verifying` add 5 (they are finishing a report), `on_job`
  adds 30. `en_route`, `unavailable` and `off_shift` scouters are not candidates;
* the skill: when the org has said which work functions are qualified for the fault's hazard type
  (`work_function.hazard_types`), an unqualified scouter adds 20; when it hasn't, the match counts for nothing;
* the load: 10 per open work order (assigned or in progress) on the scouter's crews;
* time left in the shift (from its start in the state history and the org's `shift_length_h`): 15 when what
  is left is less than the drive plus an hour;
* trust in the place: 15 for a phone that stopped sending heartbeats (`stale`), and up to 20 for a place
  that is only where they last reported, one per 10 minutes of age. A scouter with no place at all ranks
  last, as a 60 minute drive.

Every candidate carries `reasons[]` in words ("12 min drive", "qualified: line patrol", "on shift 6 h of 12").

**Recipients** (`POST /reports/{id}/notify-suggestions`). Scouters on shift who should hear about a report,
other than the one who made it, each with why:

* within the org's `notify_radius_mi` of it (straight line; `notify_radius_wide_mi` for a wire down, a
  blocked road or flooding);
* in a crew patrolling a zone it lies in;
* `en_route` to, or `on_job` at, a work order with a fault within that radius.

Each recipient gets a short draft note. The template draft says what, where from them, and what to watch;
with an extraction model configured (`FV_LLM_URL`) and `draft=auto`, the model rewrites the drafts in one
call, from the same facts and the report's `notes_for_others` when it has them (T7.27). A model draft that
adds a number the facts don't have, or doesn't answer, falls back to the template.

**Proactive.** When a high or critical fault is filed, `fv:recommend` works out both lists (template drafts),
keeps them, and posts a `dispatch_suggested` feed item ("3 scouters could take this wire down").

Every answer is kept in `app.recommendation`, so what the system suggested, and when, can be read back
(`GET /recommendations/{id}`, with the messages sent from it). Positions obey D1 exactly as the roster does.
"""

from __future__ import annotations

import asyncio
import json
import logging
import math
import re
import urllib.error
import urllib.request
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Annotated, Any, Literal
from uuid import UUID

from fastapi import APIRouter, Depends, Path, Query, Request
from psycopg.types.json import Jsonb

from . import config, feed, jobqueue, routing
from .access import permit
from .db import Principal
from .faults import FID_RE, OPEN
from .problems import ApiError, not_found
from .roster import ROSTER_SQL, live_positions_on, scouter_view

log = logging.getLogger(__name__)
router = APIRouter(tags=["dispatch"])

REC_RE = r"^rec_[0-9a-f]{32}$"
RPT_RE = r"^rpt_[0-9a-f]{32}$"
MI = 1609.344

#: Minutes added for what a scouter is doing now; states not listed are not candidates.
STATE_COST = {"available": 0, "reporting": 5, "verifying": 5, "on_job": 30}
UNQUALIFIED = 20
PER_ORDER = 10
SHORT_SHIFT = 15
STALE = 15
OLD_PLACE_MAX = 20
NO_PLACE_MIN = 60
DEFAULT_LIMIT = 5
#: Hazards that widen who hears about a report: they block or endanger the road.
WIDE = frozenset({"wire_down", "road_blocked", "flooding"})
ON_SHIFT_NOT = ("off_shift", "unavailable")
NOTE_MAX = 300
ADVICE = {
    "wire_down": "Treat it as energized and keep 35 ft back.",
    "arcing": "Keep clear.",
    "fire": "Keep clear.",
    "road_blocked": "The road may be blocked; plan another way.",
    "flooding": "Don't drive through standing water.",
    "pole_down": "Watch for lines in the road.",
    "tree_on_line": "Watch for lines in the road.",
}
COMPASS = ("north", "northeast", "east", "southeast", "south", "southwest", "west", "northwest")


def _iso(v: datetime | None) -> str | None:
    return v.astimezone(timezone.utc).isoformat().replace("+00:00", "Z") if v else None


def words(code: str | None) -> str:
    return (code or "hazard").replace("_", " ")


def minutes(seconds: float) -> int:
    return max(1, round(seconds / 60))


def span(seconds: float) -> str:
    """Whole hours, or minutes under an hour: "6 h", "40 min"."""
    return f"{int(seconds // 3600)} h" if seconds >= 3600 else f"{int(seconds // 60)} min"


def miles(meters: float) -> str:
    return f"{meters / MI:.1f} mi"


def bearing(a: tuple[float, float], b: tuple[float, float]) -> str:
    """The compass point of b as seen from a."""
    lon1, lat1, lon2, lat2 = map(math.radians, (*a, *b))
    y = math.sin(lon2 - lon1) * math.cos(lat2)
    x = math.cos(lat1) * math.sin(lat2) - math.sin(lat1) * math.cos(lat2) * math.cos(lon2 - lon1)
    deg = (math.degrees(math.atan2(y, x)) + 360) % 360
    return COMPASS[round(deg / 45) % 8]


# ---- the arithmetic (pure, golden-tested) --------------------------------------------------------------


@dataclass(frozen=True)
class Fault:
    id: str
    hazard_type: str
    severity: str
    lon: float
    lat: float


def qualified(scouter_functions: list[str], hazard: str, skills: dict[str, list[str]]) -> tuple[bool | None, str]:
    """Whether the scouter's work functions cover the hazard, and which one; None when the org hasn't said."""
    said = {code: hs for code, hs in skills.items() if hs}
    covering = sorted(code for code, hs in said.items() if hazard in hs or "*" in hs)
    if not covering:
        return None, ""
    mine = [c for c in covering if c in scouter_functions]
    return (True, mine[0]) if mine else (False, "")


def rank(fault: Fault, scouters: list[dict], legs: dict[str, routing.Leg], *, skills: dict[str, list[str]],
         function_names: dict[str, str], loads: dict[str, int], shift_starts: dict[str, datetime],
         shift_length_h: float, now: datetime, limit: int = DEFAULT_LIMIT) -> list[dict[str, Any]]:
    """Candidates for [fault], best first. `scouters` are roster views (roster.scouter_view); `legs` the drive
    from each scouter's place, by user id; the rest by user id too. Ties go by name, then id."""
    out = []
    for s in scouters:
        state = s["state"]
        if state not in STATE_COST:
            continue
        uid = s["user_id"]
        reasons: list[str] = []
        parts: dict[str, float] = {}
        leg = legs.get(uid)
        if leg is None:
            parts["drive"] = NO_PLACE_MIN
            reasons.append("place unknown")
        else:
            parts["drive"] = leg.seconds / 60
            approx = "about " if leg.approximate else ""
            reasons.append(f"{approx}{minutes(leg.seconds)} min drive ({miles(leg.meters)})")
        if STATE_COST[state]:
            parts["state"] = STATE_COST[state]
            reasons.append({"on_job": "busy on a job", "reporting": "finishing a report",
                            "verifying": "checking a transcript"}[state])
        ok, via = qualified(s["work_functions"], fault.hazard_type, skills)
        if ok is True:
            reasons.append(f"qualified: {function_names.get(via, via)}")
        elif ok is False:
            parts["skill"] = UNQUALIFIED
            reasons.append(f"not qualified for {words(fault.hazard_type)}")
        orders = loads.get(uid, 0)
        if orders:
            parts["load"] = PER_ORDER * orders
            reasons.append(f"{orders} open work order{'s' if orders != 1 else ''}")
        left_s = None
        if (start := shift_starts.get(uid)) is not None:
            on_s = max(0.0, (now - start).total_seconds())
            left_s = shift_length_h * 3600 - on_s
            reasons.append(f"on shift {span(on_s)} of {shift_length_h:g} h")
            if left_s < parts["drive"] * 60 + 3600:
                parts["shift"] = SHORT_SHIFT
                reasons.append("shift nearly over" if left_s > 0 else "past the end of the shift")
        if s["stale"]:
            parts["stale"] = STALE
            reasons.append("phone not heard from lately")
        if s["position_source"] == "last_report" and s["last_fix_at"]:
            age_min = (now - datetime.fromisoformat(s["last_fix_at"].replace("Z", "+00:00"))).total_seconds() / 60
            if (pen := min(OLD_PLACE_MAX, max(0.0, age_min / 10))) >= 1:
                parts["place_age"] = pen
                reasons.append(f"place from their last report, {minutes(age_min * 60)} min ago")
        out.append({
            "user_id": uid, "display_name": s["display_name"], "state": state, "crews": s["crews"],
            "work_functions": s["work_functions"], "position": s["position"],
            "position_source": s["position_source"],
            "eta_s": None if leg is None else round(leg.seconds),
            "distance_m": None if leg is None else round(leg.meters),
            "approximate": None if leg is None else leg.approximate,
            "qualified": ok, "open_orders": orders,
            "shift_left_s": None if left_s is None else round(left_s), "stale": s["stale"],
            "score": round(sum(parts.values()), 1), "score_parts": {k: round(v, 1) for k, v in parts.items()},
            "reasons": reasons,
        })
    out.sort(key=lambda c: (c["score"], c["display_name"] or "", c["user_id"]))
    return out[:limit]


def recipients(report: dict, scouters: list[dict], *, zones: dict[str, list[str]], jobs: dict[str, float],
               radius_m: float) -> list[dict[str, Any]]:
    """Who should hear about [report] (`lon`, `lat`, `user_id`), with why, nearest first. `zones`: the
    patrol zone names containing the report, by crew id; `jobs`: per user id, how far the fault of the work
    order they are heading to or working is from the report (only those within the radius)."""
    here = (report["lon"], report["lat"])
    out = []
    for s in scouters:
        if s["state"] in ON_SHIFT_NOT or s["user_id"] == report["user_id"]:
            continue
        why: list[str] = []
        dist = None
        if s["position"] is not None:
            there = (s["position"]["lon"], s["position"]["lat"])
            dist = routing.straight_m(there, here)
            if dist <= radius_m:
                why.append(f"{miles(dist)} {bearing(here, there)} of it")
        for crew in s["crews"]:
            for name in zones.get(crew["id"], []):
                why.append(f"patrols {name}")
        if (d := jobs.get(s["user_id"])) is not None:
            why.append(f"{'heading to' if s['state'] == 'en_route' else 'working'} a job {miles(d)} from it")
        if why:
            out.append({"user_id": s["user_id"], "display_name": s["display_name"], "state": s["state"],
                        "position": s["position"], "position_source": s["position_source"],
                        "distance_m": None if dist is None else round(dist), "reasons": why})
    out.sort(key=lambda r: (r["distance_m"] is None, r["distance_m"] or 0, r["display_name"] or "", r["user_id"]))
    return out


def template_note(report: dict, hazard: str | None, recipient: dict) -> str:
    """The draft a dispatcher starts from: what, where from them, what to watch. Facts only."""
    what = words(hazard).capitalize() if hazard else "A report"
    pos = recipient["position"]
    if pos is not None:
        d = routing.straight_m((pos["lon"], pos["lat"]), (report["lon"], report["lat"]))
        where = f"{miles(d)} {bearing((pos['lon'], pos['lat']), (report['lon'], report['lat']))} of you"
    else:
        where = "near your area"
    text = f"{what} reported {where}"
    if report.get("asset_id"):
        text += f" at {report['asset_id']}"
    text += "."
    if hazard in ADVICE:
        text += " " + ADVICE[hazard]
    if note := (report.get("notes_for_others") or "").strip():
        text += f" Scouter says: {note}"
    return text[:NOTE_MAX].rstrip()


_NUMBER = re.compile(r"\d+(?:\.\d+)?")


def grounded(text: str, facts: str) -> bool:
    """A model draft may not bring a number the facts don't have (a distance, a pole number)."""
    have = set(_NUMBER.findall(facts))
    return all(n in have for n in _NUMBER.findall(text))


# ---- drafting with the model ---------------------------------------------------------------------------

PROMPT = """You write short radio-style notes from a utility dispatcher to field scouters.
For each recipient, rewrite the draft note as one or two plain sentences, at most 200 characters.
Use only the facts given: never add a distance, direction, place, number or instruction that is not in them.
Keep any safety advice. No greeting, no sign-off. Answer with JSON only."""


#: The rewrite's answer: one note per recipient (kept to what llama.cpp enforces, test_schema_subset).
NOTES_SCHEMA = {"type": "object", "additionalProperties": False, "required": ["notes"], "properties": {
    "notes": {"type": "array", "items": {
        "type": "object", "additionalProperties": False, "required": ["user_id", "text"],
        "properties": {"user_id": {"type": "string"}, "text": {"type": "string", "maxLength": NOTE_MAX}}}}}}


class Drafter:
    """One call to the local chat model (the extraction model's endpoint) for every recipient's note."""

    def __init__(self, url: str, model: str, timeout_s: float = 20.0) -> None:
        self.url = url.rstrip("/") + "/chat/completions"
        self.model, self.timeout_s = model, timeout_s
        self.name = f"llm:{model}"

    def _call(self, facts: dict[str, Any]) -> dict[str, str]:
        body = {"model": self.model, "temperature": 0, "max_tokens": 900,
                "messages": [{"role": "system", "content": PROMPT},
                             {"role": "user", "content": json.dumps(facts, ensure_ascii=False)}],
                "response_format": {"type": "json_schema", "json_schema": {"name": "notes", "schema": NOTES_SCHEMA}},
                "chat_template_kwargs": {"enable_thinking": False}}
        req = urllib.request.Request(self.url, data=json.dumps(body).encode(), method="POST",
                                     headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=self.timeout_s) as r:  # noqa: S310 (local URL only)
            out = json.loads(json.load(r)["choices"][0]["message"]["content"])
        return {n["user_id"]: n["text"] for n in out["notes"]
                if isinstance(n, dict) and isinstance(n.get("user_id"), str) and isinstance(n.get("text"), str)}

    async def rewrite(self, report: dict, hazard: str | None, drafts: list[dict]) -> dict[str, str]:
        """Model notes by user id, for those it answered well; {} when it didn't answer."""
        facts = {"hazard": words(hazard) if hazard else None, "asset": report.get("asset_id"),
                 "summary": report.get("summary"), "notes_for_others": report.get("notes_for_others"),
                 "recipients": [{"user_id": d["user_id"], "why": d["reasons"], "draft": d["text"]} for d in drafts]}
        try:
            got = await asyncio.to_thread(self._call, facts)
        except (OSError, urllib.error.URLError, TimeoutError, ValueError, KeyError, IndexError, TypeError) as e:
            log.warning("note drafting model didn't answer, keeping the templates: %s", e)
            return {}
        good = {}
        for d in drafts:
            text = " ".join((got.get(d["user_id"]) or "").split())[:NOTE_MAX]
            if text and grounded(text, json.dumps(facts) + d["text"]):
                good[d["user_id"]] = text
        return good


def drafter_for(settings) -> Drafter | None:
    if settings is None or not getattr(settings, "llm_url", None):
        return None
    return Drafter(settings.llm_url, settings.llm_model, min(20.0, settings.llm_timeout_s))


_ROUTERS: dict[Any, routing.Router] = {}


def router_for(settings) -> routing.Router:
    """One router per configuration, so its cool-down after a failure is shared."""
    key = (getattr(settings, "routing_url", None), getattr(settings, "routing_timeout_s", 3.0),
           getattr(settings, "routing_max_snap_m", 1000.0), getattr(settings, "routing_fallback_kmh", 40.0))
    if key not in _ROUTERS:
        _ROUTERS[key] = routing.Router(key[0], timeout_s=key[1], max_snap_m=key[2], fallback_kmh=key[3])
    return _ROUTERS[key]


# ---- reading the database ------------------------------------------------------------------------------

SHIFT_START_SQL = """
SELECT e.user_id, min(e.at) AS started
FROM app.scouter_state_event e
WHERE e.user_id = ANY(%(users)s::uuid[]) AND e.state <> 'off_shift'
  AND e.at > coalesce((SELECT max(o.at) FROM app.scouter_state_event o
                       WHERE o.user_id = e.user_id AND o.state = 'off_shift'), '-infinity')
GROUP BY e.user_id"""

LOAD_SQL = """
SELECT m.user_id, count(DISTINCT w.id) AS n
FROM app.crew_member m JOIN app.work_order w ON w.org_id = m.org_id AND w.crew_id = m.crew_id
WHERE m.left_at IS NULL AND m.user_id = ANY(%(users)s::uuid[]) AND w.status IN ('assigned', 'in_progress')
GROUP BY m.user_id"""

FLAG_SQL = """SELECT id, hazard_type, severity, status, report_id, ST_X(geom::geometry) AS lon,
                     ST_Y(geom::geometry) AS lat FROM app.hazard_flag WHERE id = %s"""

REPORT_SQL = """
SELECT r.id, r.user_id, r.severity, r.body, ST_X(r.geom::geometry) AS lon, ST_Y(r.geom::geometry) AS lat,
       (SELECT f.id FROM app.hazard_flag f WHERE f.report_id = r.id ORDER BY f.created_at LIMIT 1) AS flag_id,
       (SELECT f.hazard_type FROM app.hazard_flag f WHERE f.report_id = r.id ORDER BY f.created_at LIMIT 1)
         AS flag_hazard
FROM app.report r WHERE r.id = %s"""


async def _scouters(conn, org_id) -> tuple[list[dict], datetime]:
    now = (await (await conn.execute("SELECT now() AS t")).fetchone())["t"]
    live_ok = await live_positions_on(conn, org_id)
    rows = await (await conn.execute(ROSTER_SQL, {"crew": None})).fetchall()
    return [scouter_view(r, live_ok) for r in rows], now


async def _settings(conn, org_id) -> dict[str, Any]:
    return config.merge(await config.layers_for(conn, org_id)).settings


async def _store(conn, org_id, kind: str, subject: str, body: dict, user_id) -> dict[str, Any]:
    row = await (await conn.execute(
        """INSERT INTO app.recommendation (org_id, kind, subject_id, body, created_by)
           VALUES (%s, %s, %s, %s, %s) RETURNING id, created_at""",
        (org_id, kind, subject, Jsonb(body), user_id))).fetchone()
    return {"recommendation_id": row["id"], "created_at": _iso(row["created_at"]), **body}


async def candidates(conn, org_id, flag_id: str, settings, *, limit: int = DEFAULT_LIMIT,
                     user_id=None) -> dict[str, Any]:
    """The candidate list for a fault, kept and returned; 404 when there is no such fault, 409 when closed."""
    f = await (await conn.execute(FLAG_SQL, (flag_id,))).fetchone()
    if f is None:
        raise not_found("no such fault")
    if f["status"] not in OPEN:
        raise ApiError(409, "fault_closed", f"the fault is {f['status']}; only open faults need someone")
    fault = Fault(f["id"], f["hazard_type"], f["severity"], f["lon"], f["lat"])
    scouters, now = await _scouters(conn, org_id)
    pool = [s for s in scouters if s["state"] in STATE_COST]
    users = [s["user_id"] for s in pool]
    placed = [s for s in pool if s["position"] is not None]
    rt = router_for(settings)
    got = await asyncio.to_thread(rt.to_one, [(s["position"]["lon"], s["position"]["lat"]) for s in placed],
                                  (fault.lon, fault.lat)) if placed else []
    legs = {s["user_id"]: leg for s, leg in zip(placed, got, strict=True)}
    wf = await (await conn.execute("SELECT code, name, hazard_types FROM app.work_function")).fetchall()
    loads = {str(r["user_id"]): r["n"] for r in await (await conn.execute(LOAD_SQL, {"users": users})).fetchall()}
    starts = {str(r["user_id"]): r["started"]
              for r in await (await conn.execute(SHIFT_START_SQL, {"users": users})).fetchall()}
    org = await _settings(conn, org_id)
    ranked = rank(fault, pool, legs, skills={r["code"]: list(r["hazard_types"]) for r in wf},
                  function_names={r["code"]: r["name"] for r in wf}, loads=loads, shift_starts=starts,
                  shift_length_h=org["shift_length_h"], now=now, limit=limit)
    body = {"kind": "candidates", "flag_id": fault.id, "hazard_type": fault.hazard_type, "severity": fault.severity,
            "as_of": _iso(now), "routing": "osrm" if any(not leg.approximate for leg in got) else "estimate",
            "considered": len(pool), "candidates": ranked}
    return await _store(conn, org_id, "candidates", fault.id, body, user_id)


async def notify(conn, org_id, report_id: str, settings, *, draft: Literal["auto", "template"] = "template",
                 user_id=None) -> dict[str, Any]:
    """Who should hear about a report, each with a draft note; kept and returned."""
    r = await (await conn.execute(REPORT_SQL, (report_id,))).fetchone()
    if r is None:
        raise not_found("no such report")
    if r["lon"] is None:
        raise ApiError(409, "no_location", "the report has no place yet, so nobody is near it")
    fields = (r["body"] or {}).get("fields") or {}
    hazard = fields.get("hazard") or (r["flag_hazard"] if r["flag_hazard"] != "unclassified_hazard" else None)
    org = await _settings(conn, org_id)
    radius = (org["notify_radius_wide_mi"] if hazard in WIDE else org["notify_radius_mi"]) * MI
    report = {"id": r["id"], "user_id": str(r["user_id"]) if r["user_id"] else None, "lon": r["lon"],
              "lat": r["lat"], "asset_id": fields.get("asset_id"), "summary": fields.get("summary"),
              "notes_for_others": fields.get("notes_for_others")}
    scouters, now = await _scouters(conn, org_id)
    zones: dict[str, list[str]] = {}
    for z in await (await conn.execute(
            """SELECT z.crew_id, z.name FROM app.patrol_zone z
               WHERE z.crew_id IS NOT NULL AND z.status <> 'closed'
                 AND ST_Intersects(z.geom, ST_SetSRID(ST_MakePoint(%s, %s), 4326)::geography)
               ORDER BY z.name""", (r["lon"], r["lat"]))).fetchall():
        zones.setdefault(z["crew_id"], []).append(z["name"])
    jobs = {str(j["user_id"]): j["d"] for j in await (await conn.execute(
        """SELECT s.user_id, min(ST_Distance(f.geom, ST_SetSRID(ST_MakePoint(%s, %s), 4326)::geography)) AS d
           FROM app.scouter_state s
           JOIN app.work_order_flag wf ON wf.org_id = s.org_id AND wf.work_order_id = s.work_order_id
           JOIN app.hazard_flag f ON f.org_id = wf.org_id AND f.id = wf.flag_id
           WHERE s.state IN ('en_route', 'on_job') AND s.work_order_id IS NOT NULL
           GROUP BY s.user_id
           HAVING min(ST_Distance(f.geom, ST_SetSRID(ST_MakePoint(%s, %s), 4326)::geography)) <= %s""",
        (r["lon"], r["lat"], r["lon"], r["lat"], radius))).fetchall()}
    rec = recipients(report, scouters, zones=zones, jobs=jobs, radius_m=radius)
    for x in rec:
        x["text"], x["drafted_by"] = template_note(report, hazard, x), "template"
    if draft == "auto" and rec and (d := drafter_for(settings)) is not None:
        for uid, text in (await d.rewrite(report, hazard, rec)).items():
            for x in rec:
                if x["user_id"] == uid:
                    x["text"], x["drafted_by"] = text, d.name
    urgent = r["severity"] in ("high", "critical") or hazard in WIDE
    body = {"kind": "notify", "report_id": r["id"], "flag_id": r["flag_id"], "hazard": hazard, "as_of": _iso(now),
            "radius_m": round(radius), "recipients": rec,
            "message": {"priority": "urgent" if urgent else "normal",
                        "refs": {k: v for k, v in (("report_id", r["id"]), ("flag_id", r["flag_id"])) if v}}}
    return await _store(conn, org_id, "notify", r["id"], body, user_id)


# ---- routes --------------------------------------------------------------------------------------------


@router.get("/hazard-flags/{fid}/candidates", operation_id="getFaultCandidates")
async def get_candidates(fid: Annotated[str, Path(pattern=FID_RE)], request: Request,
                         p: Principal = Depends(permit("recommend.read")),
                         limit: Annotated[int, Query(ge=1, le=50)] = DEFAULT_LIMIT) -> dict[str, Any]:
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        return await candidates(conn, p.org_id, fid, request.app.state.settings, limit=limit, user_id=p.user_id)


@router.post("/reports/{rid}/notify-suggestions", operation_id="suggestNotifications")
async def post_notify(rid: Annotated[str, Path(pattern=RPT_RE)], request: Request,
                      p: Principal = Depends(permit("recommend.read")),
                      draft: Annotated[Literal["auto", "template"], Query()] = "auto") -> dict[str, Any]:
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        return await notify(conn, p.org_id, rid, request.app.state.settings, draft=draft, user_id=p.user_id)


@router.get("/recommendations/{rec_id}", operation_id="getRecommendation")
async def get_recommendation(rec_id: Annotated[str, Path(pattern=REC_RE)], request: Request,
                             p: Principal = Depends(permit("recommend.read"))) -> dict[str, Any]:
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        r = await (await conn.execute("SELECT * FROM app.recommendation WHERE id = %s", (rec_id,))).fetchone()
        if r is None:
            raise not_found("no such recommendation")
        sent = await (await conn.execute(
            "SELECT id FROM app.dispatch_message WHERE source_recommendation_id = %s ORDER BY created_at, id",
            (rec_id,))).fetchall()
    return {"recommendation_id": r["id"], "kind": r["kind"], "subject_id": r["subject_id"],
            "created_at": _iso(r["created_at"]), "created_by": str(r["created_by"]) if r["created_by"] else None,
            "body": r["body"], "message_ids": [m["id"] for m in sent]}


# ---- proactive -----------------------------------------------------------------------------------------

SAFETY = ("high", "critical")


async def enqueue(conn, org_id, flag_id: str, severity: str) -> None:
    """After a fault is filed (in the filer's transaction): a high or critical one gets suggestions."""
    if severity in SAFETY:
        await jobqueue.enqueue(conn, "fv:recommend", queue="notify",
                               args={"org_id": str(org_id), "flag_id": flag_id}, key=f"recommend:{flag_id}")


def headline(hazard: str, cands: list[dict]) -> str:
    if not cands:
        return f"No scouter is free to take this {words(hazard)}"
    who = ", ".join(f"{c['display_name'] or 'a scouter'} {minutes(c['eta_s']) if c['eta_s'] is not None else '?'} min"
                    for c in cands[:3])
    n = len(cands)
    return f"{n} scouter{'s' if n != 1 else ''} could take this {words(hazard)}: {who}"


@jobqueue.tasks.task(name="recommend", queue="notify")
async def recommend(org_id: str, flag_id: str) -> None:
    res = jobqueue.resources()
    async with res.db.tx(UUID(org_id)) as conn:
        try:
            c = await candidates(conn, org_id, flag_id, res.settings, limit=3)
        except ApiError:
            return   # gone or closed already
        fl = await (await conn.execute(FLAG_SQL, (flag_id,))).fetchone()
        n = None
        if fl["report_id"]:
            try:
                n = await notify(conn, org_id, fl["report_id"], res.settings, draft="template")
            except ApiError:
                n = None   # no place yet: nobody to tell
        await feed.add(conn, org_id, "dispatch_suggested", headline(c["hazard_type"], c["candidates"]),
                       severity=c["severity"], point=(fl["lon"], fl["lat"]),
                       refs={"flag_id": flag_id, "report_id": fl["report_id"],
                             "recommendation_id": c["recommendation_id"]},
                       body={"candidates": [{k: x[k] for k in ("user_id", "display_name", "eta_s", "score", "reasons")}
                                            for x in c["candidates"]],
                             "notify_recommendation_id": n["recommendation_id"] if n else None,
                             "notify_count": len(n["recipients"]) if n else 0})
