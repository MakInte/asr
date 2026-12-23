"""The live data feed (Rscribe plan T7.14): what a dispatcher sees go by, newest first, filtered and streamed.

Writing. Each producer below is called by the change it mirrors, inside that change's transaction. `add`
emits a dashboard `feed` event and stores the item under the event's `seq` (migration 0041), so items commit
in `seq` order and a stream resumes after an item as after any event. The producers:

* `report_submitted`: a report stored (report_store: the pipeline's or a stub's result, an urgent placeholder);
* `transcript_verified`: a scouter checked a transcript (verification.py);
* `photo_added`: a photo stored (photos.py);
* `photo_captioned`: the vision model captioned a photo (captions.py, T7.28): the caption is the headline,
  marked machine-made in the body; always `info`, whatever the caption says;
* `fault_filed`, `fault_changed`: a fault filed (faults.file_flag, the urgent fast path included), moved
  through its states, classified from a voice report, assigned with a work order;
* `scouter_state`: a scouter's change of state, throttled with its dashboard event (scouterstate.py): one item
  per announcement, giving the state at that time. Its place only while the org's `live_positions` is on;
* `weather_alert`: a weather layer imported (layers.py); its place is the features' bounding box;
* `break_glass`: a request, decision, revocation or lapse (breakglass.py).

The headline is fixed when the item is written: a report's `dispatcher_headline` (T7.27) when it has one,
otherwise a template with the scouter's display name.

Reading. `GET /feed` pages items newest first (`before`), or oldest first after a seq (`after`, for catching
up). `GET /events/dashboard?feed=1` sends each new item whole (`event: feed`) instead of a fetch notice.
Both apply, in this order:

* RLS: tenant, and territory (an item outside a restricted user's territories, or with no place, is hidden
  unless it is about the user);
* guests (an assignment with `expires_at`) see only items about themselves;
* break-glass items: admins and auditors see all, anyone else their own (as `listBreakGlass`);
* audio: only `feed.audio` (supervisors, admins) gets `audio_session_id`; auditors and dispatchers get none;
* the caller's filter: a saved one (`filter_id`), the query's own fields, or both (all must match).

Saved filters (`/feed-filters`) are the caller's own: name and rule (types, minimum severity, bbox, users, text).
"""

from __future__ import annotations

import json
from datetime import datetime, timezone
from typing import Annotated, Any, Literal
from uuid import UUID

from fastapi import APIRouter, Depends, Path, Query, Request
from fastapi.responses import JSONResponse, Response
from psycopg.types.json import Jsonb
from pydantic import BaseModel, ConfigDict, Field, ValidationError

from . import config, events
from .access import allows, permit
from .db import Principal
from .problems import ApiError, not_found

router = APIRouter(tags=["dispatch"])

FeedType = Literal["report_submitted", "transcript_verified", "photo_added", "photo_captioned", "fault_filed",
                   "fault_changed", "scouter_state", "message_sent", "message_delivered", "message_spoken", "message_acknowledged",
                   "link_suggested", "weather_alert", "break_glass", "dispatch_suggested"]
TYPES: tuple[str, ...] = FeedType.__args__  # type: ignore[attr-defined]
Severity = Literal["info", "low", "medium", "high", "critical"]
SEVERITY_RANK = {"info": 0, "low": 1, "medium": 2, "high": 3, "critical": 4}
FF_RE = r"^ff_[0-9a-f]{32}$"
MAX_FILTERS = 50
HEADLINE_MAX = 300

STATE_WORDS = {"off_shift": "went off shift", "available": "is available", "reporting": "is making a report",
               "verifying": "is checking a transcript", "en_route": "is on the way to a job", "on_job": "is on a job",
               "unavailable": "is unavailable"}


def _iso(v: datetime | None) -> str | None:
    return v.astimezone(timezone.utc).isoformat().replace("+00:00", "Z") if v else None


def _words(code: str | None) -> str:
    return (code or "").replace("_", " ")


# ---- writing ---------------------------------------------------------------------------------------------


async def add(conn, org_id: UUID | str, type_: str, headline: str, *, severity: str | None = None,
              user_id: UUID | str | None = None, refs: dict[str, Any] | None = None,
              body: dict[str, Any] | None = None, point: tuple[float, float] | None = None,
              geometry: dict[str, Any] | str | None = None) -> int:
    """One feed item, in the caller's transaction; returns its seq. `point` is (lon, lat); `geometry` GeoJSON."""
    if type_ not in TYPES:
        raise ValueError(f"unknown feed item type {type_!r}")
    headline = " ".join(headline.split())[:HEADLINE_MAX] or _words(type_)
    if point is not None and point[0] is not None and point[1] is not None:
        geometry = {"type": "Point", "coordinates": [float(point[0]), float(point[1])]}
    if isinstance(geometry, dict):
        geometry = json.dumps(geometry)
    seq = await events.emit(conn, org_id, "dashboard", "feed")
    await conn.execute(
        """INSERT INTO app.feed_item (org_id, seq, type, severity, geom, user_id, refs, headline, body)
           VALUES (%s, %s, %s, %s,
                   CASE WHEN %s::text IS NULL THEN NULL ELSE ST_GeomFromGeoJSON(%s::text)::geography END,
                   %s, %s, %s, %s)""",
        (org_id, seq, type_, severity, geometry, geometry, user_id,
         Jsonb({k: v for k, v in (refs or {}).items() if v is not None}), headline, Jsonb(body or {})))
    return seq


async def _name(conn, user_id: UUID | str | None) -> str:
    if user_id is None:
        return "Someone"
    row = await (await conn.execute("SELECT display_name FROM app.app_user WHERE id = %s", (user_id,))).fetchone()
    return row["display_name"] if row and row["display_name"] else "A scouter"


REPORTS_SQL = """
SELECT r.id, r.session_id, r.user_id, r.severity, r.urgent, r.placeholder, r.report_type,
       r.body ->> 'title' AS title, r.body #>> '{fields,dispatcher_headline}' AS dispatcher_headline,
       ST_X(r.geom::geometry) AS lon, ST_Y(r.geom::geometry) AS lat, u.display_name,
       (SELECT f.id FROM app.hazard_flag f WHERE f.report_id = r.id ORDER BY f.created_at LIMIT 1) AS flag_id
FROM app.report r LEFT JOIN app.app_user u ON u.id = r.user_id
WHERE r.id = ANY(%s) ORDER BY array_position(%s::text[], r.id)"""


async def report_submitted(conn, org_id: UUID | str, report_ids: list[str]) -> None:
    """One item per stored report, in the order given."""
    if not report_ids:
        return
    for r in await (await conn.execute(REPORTS_SQL, (report_ids, report_ids))).fetchall():
        what = r["title"] or _words(r["report_type"])
        if r["placeholder"]:
            headline = f"{r['display_name'] or 'A scouter'} flagged an urgent hazard (unconfirmed)"
        else:
            headline = r["dispatcher_headline"] or f"{r['display_name'] or 'A scouter'}: {what}"
        await add(conn, org_id, "report_submitted", headline, severity=r["severity"], user_id=r["user_id"],
                  point=(r["lon"], r["lat"]),
                  refs={"report_id": r["id"], "session_id": r["session_id"], "flag_id": r["flag_id"]},
                  body={"report_type": r["report_type"], "title": r["title"], "urgent": bool(r["urgent"]),
                        "placeholder": bool(r["placeholder"])})


async def transcript_verified(conn, org_id: UUID | str, session_id: str, user_id: UUID | str, *, mode: str,
                              edits: int, photos: int) -> None:
    """A scouter checked a transcript. No place: the report that follows carries one."""
    name = await _name(conn, user_id)
    fixes = f", {edits} correction{'s' if edits != 1 else ''}" if edits else ""
    headline = f"{name} checked a transcript{fixes}"
    await add(conn, org_id, "transcript_verified", headline, severity="info", user_id=user_id,
              refs={"session_id": session_id}, body={"mode": mode, "edits": edits, "photos": photos})


async def photo_added(conn, org_id: UUID | str, photo: dict[str, Any], user_id: UUID | str) -> None:
    """`photo`: the stored row (photos.COLS) with `lon`, `lat`."""
    name = await _name(conn, user_id)
    to = " to a fault" if photo.get("flag_id") else (" to a report" if photo.get("session_id") else "")
    await add(conn, org_id, "photo_added", f"{name} added a photo{to}", severity="info", user_id=user_id,
              point=(photo.get("lon"), photo.get("lat")),
              refs={"photo_id": photo["id"], "flag_id": photo.get("flag_id"), "session_id": photo.get("session_id")},
              body={"kind": photo.get("kind"), "layer": photo.get("layer")})


async def photo_captioned(conn, org_id: UUID | str, photo: dict[str, Any], caption: dict[str, Any]) -> None:
    """`photo`: captions.PHOTO_SQL's row; `caption`: captions.view. Severity stays `info`: a caption never
    rates anything (T7.28)."""
    await add(conn, org_id, "photo_captioned", f"Photo (machine caption): {caption['text']}", severity="info",
              user_id=photo.get("uploaded_by"), point=(photo.get("lon"), photo.get("lat")),
              refs={"photo_id": photo["id"], "flag_id": photo.get("flag_id"), "session_id": photo.get("session_id")},
              body={"caption": caption["text"], "equipment": caption["equipment"], "damage": caption["damage"],
                    "machine_made": True, "model": caption["model"]})


FLAG_SQL = """
SELECT f.id, f.hazard_type, f.severity, f.status, f.report_id, f.identified_by,
       ST_X(f.geom::geometry) AS lon, ST_Y(f.geom::geometry) AS lat
FROM app.hazard_flag f WHERE f.id = %s"""


async def fault_filed(conn, org_id: UUID | str, flag_id: str) -> None:
    f = await (await conn.execute(FLAG_SQL, (flag_id,))).fetchone()
    if f is None:
        return
    name = await _name(conn, f["identified_by"])
    await add(conn, org_id, "fault_filed", f"{name} reported a {_words(f['hazard_type'])} fault",
              severity=f["severity"], user_id=f["identified_by"], point=(f["lon"], f["lat"]),
              refs={"flag_id": f["id"], "report_id": f["report_id"]},
              body={"hazard_type": f["hazard_type"], "status": f["status"]})


async def fault_changed(conn, org_id: UUID | str, flag_id: str, actor: UUID | str | None, what: str, *,
                        from_status: str | None = None) -> None:
    """`what`: how it changed, after the fault's name ("moved to remediated", "classified as ...")."""
    f = await (await conn.execute(FLAG_SQL, (flag_id,))).fetchone()
    if f is None:
        return
    who = f"{await _name(conn, actor)}: " if actor is not None else ""
    await add(conn, org_id, "fault_changed", f"{who}{_words(f['hazard_type'])} fault {what}",
              severity=f["severity"], user_id=actor, point=(f["lon"], f["lat"]),
              refs={"flag_id": f["id"], "report_id": f["report_id"]},
              body={"hazard_type": f["hazard_type"], "status": f["status"], "from_status": from_status})


SEVERITY_ORDER = ("info", "low", "medium", "high", "critical")


async def link_suggested(conn, org_id: UUID | str, link_id: str) -> None:
    """T7.21: the system thinks two faults are one hazard (or related); a person confirms or rejects it."""
    l = await (await conn.execute(
        """SELECT l.id, l.a, l.b, l.kind, l.score, l.reasons,
                  ST_Distance(fa.geom, fb.geom) AS distance_m FROM app.fault_link l
           JOIN app.hazard_flag fa ON fa.id = l.a JOIN app.hazard_flag fb ON fb.id = l.b WHERE l.id = %s""",
        (link_id,))).fetchone()
    if l is None:
        return
    fa, fb = [await (await conn.execute(FLAG_SQL, (x,))).fetchone() for x in (l["a"], l["b"])]
    new, old = (fb, fa) if l["b"] > l["a"] else (fa, fb)    # ids are time-ordered (uuidv7)
    ft = round(float(l["distance_m"]) / 0.3048)
    what = "Possible duplicate" if l["kind"] == "duplicate" else "Possibly related"
    await add(conn, org_id, "link_suggested",
              f"{what}: {_words(new['hazard_type'])} fault {ft} ft from a {_words(old['hazard_type'])} fault",
              severity=max(fa["severity"], fb["severity"], key=SEVERITY_ORDER.index), point=(new["lon"], new["lat"]),
              refs={"flag_id": new["id"], "other_flag_id": old["id"], "link_id": l["id"]},
              body={"kind": l["kind"], "score": l["score"], "reasons": l["reasons"], "distance_ft": ft})


async def scouter_state(conn, org_id: UUID | str, user_id: UUID | str) -> None:
    """The scouter's state now (called where the throttled dashboard event is emitted)."""
    s = await (await conn.execute(
        """SELECT s.state, s.reason, s.since, s.work_order_id, s.session_id, s.position_source,
                  ST_X(s.position::geometry) AS lon, ST_Y(s.position::geometry) AS lat, u.display_name
           FROM app.scouter_state s LEFT JOIN app.app_user u ON u.id = s.user_id
           WHERE s.user_id = %s""", (user_id,))).fetchone()
    if s is None:
        return
    live = config.merge(await config.layers_for(conn, org_id)).settings.get("live_positions", False)
    point = (s["lon"], s["lat"]) if live and s["position_source"] != "none" else None
    reason = f" ({_words(s['reason'])})" if s["reason"] and s["state"] == "unavailable" else ""
    headline = f"{s['display_name'] or 'A scouter'} {STATE_WORDS.get(s['state'], _words(s['state']))}{reason}"
    await add(conn, org_id, "scouter_state", headline, severity="info", user_id=user_id, point=point,
              refs={"work_order_id": s["work_order_id"], "session_id": s["session_id"]},
              body={"state": s["state"], "reason": s["reason"], "since": _iso(s["since"])})


async def weather_alert(conn, org_id: UUID | str, layer: dict[str, Any], actor: UUID | str | None) -> None:
    """A weather layer imported; its place is its features' bounding box."""
    box = await (await conn.execute(
        "SELECT ST_AsGeoJSON(ST_Envelope(ST_Collect(geom::geometry)), 7) AS g FROM app.weather_feature "
        "WHERE layer_id = %s", (layer["id"],))).fetchone()
    headline = f"Weather: {layer['name']} ({_words(layer['kind'])})"
    await add(conn, org_id, "weather_alert", headline, severity="medium", user_id=actor,
              geometry=box["g"] if box else None,
              refs={"weather_layer_id": layer["id"], "storm_event_id": layer.get("storm_event_id")},
              body={"kind": layer["kind"], "source": layer.get("source"),
                    "valid_from": _iso(layer.get("valid_from")), "valid_to": _iso(layer.get("valid_to"))})


BREAK_GLASS_WORDS = {"requested": "asked for the {role} role for {minutes} min",
                     "approved": "was given the {role} role for {minutes} min",
                     "denied": "was refused the {role} role",
                     "revoked": "lost the {role} role (revoked)",
                     "expired": "no longer has the {role} role (time ran out)",
                     "lapsed": "'s request for the {role} role lapsed undecided"}


async def break_glass(conn, org_id: UUID | str, grant: dict[str, Any], what: str) -> None:
    """`grant`: a break_glass row (requested_by, role, minutes, id); `what`: a BREAK_GLASS_WORDS key."""
    name = await _name(conn, grant["requested_by"])
    text = BREAK_GLASS_WORDS[what].format(role=grant["role"], minutes=grant.get("minutes") or "?")
    headline = f"{name}{text}" if text.startswith("'") else f"{name} {text}"
    await add(conn, org_id, "break_glass", headline, severity="high" if what == "requested" else "info",
              user_id=grant["requested_by"], refs={"break_glass_id": grant["id"]},
              body={"change": what, "role": grant["role"]})


# ---- reading ---------------------------------------------------------------------------------------------


def _closed(**kw: Any) -> ConfigDict:
    return ConfigDict(extra="forbid", **kw)


class FilterRule(BaseModel):
    model_config = _closed()
    types: Annotated[list[FeedType], Field(min_length=1, max_length=len(TYPES))] | None = None
    min_severity: Severity | None = None
    bbox: Annotated[list[float], Field(min_length=4, max_length=4)] | None = None
    user_ids: Annotated[list[UUID], Field(min_length=1, max_length=100)] | None = None
    q: Annotated[str, Field(min_length=1, max_length=200)] | None = None


class FilterBody(BaseModel):
    model_config = _closed()
    name: Annotated[str, Field(min_length=1, max_length=100)]
    rule: FilterRule


class FilterPatch(BaseModel):
    model_config = _closed()
    name: Annotated[str, Field(min_length=1, max_length=100)] | None = None
    rule: FilterRule | None = None


def _parse(model: type[BaseModel], raw: Any) -> Any:
    from .sessions import validation_errors
    try:
        return model.model_validate(raw)
    except ValidationError as e:
        raise ApiError(422, "schema_invalid_fields", "body does not match the API", errors=validation_errors(e)) from e


def _check_bbox(b: list[float] | tuple[float, ...] | None, status: int = 422) -> None:
    """A query's bad bbox is 400 (as listAssets), a saved rule's 422."""
    if b is None:
        return
    w, s, e, n = b
    if not (-180 <= w < e <= 180 and -90 <= s < n <= 90):
        raise ApiError(status, "invalid_bbox", "bbox is min_lon,min_lat,max_lon,max_lat, inside the globe")


def where(rules: list[FilterRule], *, me: UUID, guest: bool, all_break_glass: bool) -> tuple[str, dict[str, Any]]:
    """The SQL condition (on alias `i`) for what the caller may see and asked for, and its parameters."""
    conds = ["(i.type <> 'break_glass' OR %(bg_all)s OR i.user_id = %(me)s)"]
    params: dict[str, Any] = {"me": me, "bg_all": all_break_glass}
    if guest:
        conds.append("i.user_id = %(me)s")
    for n, r in enumerate(rules):
        if r.types:
            conds.append(f"i.type = ANY(%(types{n})s)")
            params[f"types{n}"] = list(r.types)
        if r.min_severity:
            conds.append(f"i.severity = ANY(%(sev{n})s)")
            params[f"sev{n}"] = [s for s, k in SEVERITY_RANK.items() if k >= SEVERITY_RANK[r.min_severity]]
        if r.bbox:
            conds.append(f"ST_Intersects(i.geom, ST_MakeEnvelope(%(w{n})s, %(s{n})s, %(e{n})s, %(n{n})s, 4326)::geography)")
            params.update({f"w{n}": r.bbox[0], f"s{n}": r.bbox[1], f"e{n}": r.bbox[2], f"n{n}": r.bbox[3]})
        if r.user_ids:
            conds.append(f"i.user_id = ANY(%(users{n})s)")
            params[f"users{n}"] = list(r.user_ids)
        if r.q:
            conds.append(f"i.headline ILIKE %(q{n})s ESCAPE '\\'")
            esc = r.q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            params[f"q{n}"] = f"%{esc}%"
    return " AND ".join(conds), params


ITEM_COLS = """i.seq, i.at, i.type, i.severity, i.user_id, i.refs, i.headline, i.body,
               ST_AsGeoJSON(i.geom, 7)::jsonb AS geometry, u.display_name AS user_name"""
FROM_ITEMS = "FROM app.feed_item i LEFT JOIN app.app_user u ON u.id = i.user_id"

LINKS = {"report_id": "/api/v1/reports/{}", "flag_id": "/api/v1/hazard-flags/{}", "photo_id": "/api/v1/photos/{}",
         "work_order_id": "/api/v1/work-orders/{}", "weather_layer_id": "/api/v1/weather-layers/{}",
         "break_glass_id": "/api/v1/break-glass", "message_id": "/api/v1/messages/{}",
         "recommendation_id": "/api/v1/recommendations/{}", "link_id": "/api/v1/fault-links/{}",
         "other_flag_id": "/api/v1/hazard-flags/{}"}


def render(r: dict[str, Any], *, audio: bool) -> dict[str, Any]:
    refs = dict(r["refs"] or {})
    playable = audio and r["type"] in ("report_submitted", "transcript_verified") and refs.get("session_id")
    return {"seq": r["seq"], "at": _iso(r["at"]), "type": r["type"], "severity": r["severity"],
            "headline": r["headline"], "user_id": str(r["user_id"]) if r["user_id"] else None,
            "user_name": r["user_name"], "geometry": r["geometry"], "refs": refs,
            "links": {k.removesuffix("_id"): LINKS[k].format(v) for k, v in refs.items() if k in LINKS},
            "audio_session_id": refs["session_id"] if playable else None, "body": r["body"] or {}}


class Viewer:
    """What one caller may see of the feed, and with which filters; built once per request or stream."""

    def __init__(self, request: Request, p: Principal, rules: list[FilterRule]) -> None:
        access = request.state.access
        wf = access.work_functions
        self.p = p
        self.audio = allows(p.roles, "feed.audio", wf)
        self.cond, self.params = where(rules, me=p.user_id, guest=access.expires_at is not None,
                                       all_break_glass=allows(p.roles, "break_glass.read_all", wf))

    async def items(self, conn, seqs: list[int]) -> dict[int, dict[str, Any]]:
        """The visible, matching items among `seqs` (a stream's page of `feed` events), by seq."""
        if not seqs:
            return {}
        rows = await (await conn.execute(f"SELECT {ITEM_COLS} {FROM_ITEMS} WHERE i.seq = ANY(%(seqs)s) AND {self.cond}",
                                         {**self.params, "seqs": seqs})).fetchall()
        return {r["seq"]: render(r, audio=self.audio) for r in rows}


async def _saved_rule(conn, filter_id: str | None) -> list[FilterRule]:
    if filter_id is None:
        return []
    row = await (await conn.execute("SELECT rule FROM app.feed_filter WHERE id = %s", (filter_id,))).fetchone()
    if row is None:
        raise not_found("no such feed filter")
    return [FilterRule.model_validate(row["rule"])]


def _query_rule(types: str | None, severity: str | None, bbox: str | None, user: UUID | None,
                q: str | None) -> FilterRule | None:
    raw: dict[str, Any] = {}
    if types:
        raw["types"] = [t.strip() for t in types.split(",") if t.strip()]
    if severity:
        raw["min_severity"] = severity
    if bbox:
        try:
            raw["bbox"] = [float(v) for v in bbox.split(",")]
        except ValueError:
            raise ApiError(400, "invalid_bbox", "bbox is min_lon,min_lat,max_lon,max_lat") from None
    if user:
        raw["user_ids"] = [user]
    if q:
        raw["q"] = q
    if not raw:
        return None
    try:
        rule = FilterRule.model_validate(raw)
    except ValidationError as e:
        bad = {str(err["loc"][0]) for err in e.errors()}
        raise ApiError(400, "invalid_request", f"bad feed query: {', '.join(sorted(bad))}") from None
    _check_bbox(rule.bbox, 400)
    return rule


async def viewer_for(request: Request, p: Principal, conn, *, filter_id: str | None = None,
                     query: FilterRule | None = None) -> Viewer:
    rules = await _saved_rule(conn, filter_id)
    return Viewer(request, p, rules + ([query] if query else []))


FfId = Annotated[str, Path(pattern=FF_RE)]


@router.get("/feed", operation_id="listFeed")
async def list_feed(request: Request, p: Principal = Depends(permit("feed.read")),
                    filter_id: Annotated[str | None, Query(pattern=FF_RE)] = None,
                    types: Annotated[str | None, Query(max_length=400)] = None,
                    severity: Severity | None = None,
                    bbox: Annotated[str | None, Query(max_length=100)] = None,
                    user: UUID | None = None,
                    q: Annotated[str | None, Query(min_length=1, max_length=200)] = None,
                    after: Annotated[int | None, Query(ge=0)] = None,
                    before: Annotated[int | None, Query(ge=1)] = None,
                    limit: Annotated[int, Query(ge=1, le=200)] = 50):
    """Newest first (page with `before`); with `after`, the items after that seq, oldest first."""
    if after is not None and before is not None:
        raise ApiError(400, "invalid_request", "give after or before, not both")
    query = _query_rule(types, severity, bbox, user, q)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        v = await viewer_for(request, p, conn, filter_id=filter_id, query=query)
        params = {**v.params, "after": after, "before": before, "limit": limit + 1}
        if after is not None:
            sql = f"SELECT {ITEM_COLS} {FROM_ITEMS} WHERE i.seq > %(after)s AND {v.cond} ORDER BY i.seq LIMIT %(limit)s"
        else:
            sql = (f"SELECT {ITEM_COLS} {FROM_ITEMS} WHERE (%(before)s::bigint IS NULL OR i.seq < %(before)s) "
                   f"AND {v.cond} ORDER BY i.seq DESC LIMIT %(limit)s")
        rows = await (await conn.execute(sql, params)).fetchall()
        head = await (await conn.execute("SELECT seq FROM app.event_head")).fetchone()
    more = len(rows) > limit
    rows = rows[:limit]
    items = [render(r, audio=v.audio) for r in rows]
    nxt: dict[str, int] | None = None
    if more:
        nxt = {"after": rows[-1]["seq"]} if after is not None else {"before": rows[-1]["seq"]}
    return JSONResponse({"items": items, "next": nxt, "head": head["seq"] if head else 0},
                        headers={"Cache-Control": "no-store"})


# ---- saved filters ---------------------------------------------------------------------------------------

FILTER_COLS = "id, name, rule, created_at, updated_at"


def filter_view(r: dict[str, Any]) -> dict[str, Any]:
    return {"id": r["id"], "name": r["name"], "rule": r["rule"], "created_at": _iso(r["created_at"]),
            "updated_at": _iso(r["updated_at"])}


def _rule_json(rule: FilterRule) -> dict[str, Any]:
    _check_bbox(rule.bbox)
    return rule.model_dump(mode="json", exclude_none=True)


async def _insert_or_conflict(conn, sql: str, args: tuple) -> dict[str, Any] | None:
    try:
        async with conn.transaction():
            return await (await conn.execute(sql, args)).fetchone()
    except Exception as e:  # noqa: BLE001 - the unique name index decides
        if getattr(e, "sqlstate", None) == "23505":
            raise ApiError(409, "filter_name_taken", "you already have a feed filter with this name") from None
        raise


@router.post("/feed-filters", operation_id="createFeedFilter")
async def create_filter(request: Request, p: Principal = Depends(permit("feed.read"))):
    from .sessions import read_json
    body: FilterBody = _parse(FilterBody, await read_json(request, 16 * 1024))
    rule = _rule_json(body.rule)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        n = await (await conn.execute("SELECT count(*) AS n FROM app.feed_filter")).fetchone()
        if n["n"] >= MAX_FILTERS:
            raise ApiError(409, "too_many_filters", f"you can keep at most {MAX_FILTERS} feed filters")
        row = await _insert_or_conflict(
            conn, f"INSERT INTO app.feed_filter (org_id, user_id, name, rule) VALUES (%s, %s, %s, %s) "
                  f"RETURNING {FILTER_COLS}", (p.org_id, p.user_id, body.name, Jsonb(rule)))
    return JSONResponse(filter_view(row), status_code=201)


@router.get("/feed-filters", operation_id="listFeedFilters")
async def list_filters(request: Request, p: Principal = Depends(permit("feed.read"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(f"SELECT {FILTER_COLS} FROM app.feed_filter ORDER BY name, id")).fetchall()
    return {"filters": [filter_view(r) for r in rows]}


@router.get("/feed-filters/{filter_id}", operation_id="getFeedFilter")
async def get_filter(filter_id: FfId, request: Request, p: Principal = Depends(permit("feed.read"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(f"SELECT {FILTER_COLS} FROM app.feed_filter WHERE id = %s",
                                        (filter_id,))).fetchone()
    if row is None:
        raise not_found("no such feed filter")
    return filter_view(row)


@router.patch("/feed-filters/{filter_id}", operation_id="updateFeedFilter")
async def update_filter(filter_id: FfId, request: Request, p: Principal = Depends(permit("feed.read"))):
    from .sessions import read_json
    body: FilterPatch = _parse(FilterPatch, await read_json(request, 16 * 1024))
    rule = _rule_json(body.rule) if body.rule is not None else None
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await _insert_or_conflict(
            conn, f"""UPDATE app.feed_filter SET name = coalesce(%s, name), rule = coalesce(%s, rule),
                          updated_at = now() WHERE id = %s RETURNING {FILTER_COLS}""",
            (body.name, Jsonb(rule) if rule is not None else None, filter_id))
    if row is None:
        raise not_found("no such feed filter")
    return filter_view(row)


@router.delete("/feed-filters/{filter_id}", operation_id="deleteFeedFilter")
async def delete_filter(filter_id: FfId, request: Request, p: Principal = Depends(permit("feed.read"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute("DELETE FROM app.feed_filter WHERE id = %s RETURNING id",
                                        (filter_id,))).fetchone()
    if row is None:
        raise not_found("no such feed filter")
    return Response(status_code=204)
