"""The roster and its statistics (Rscribe plan T7.13): who is out, where they stand, and how their shifts went.

`GET /roster` lists every scouter (an active user with the `field_worker` role, or anyone whose phone has
reported a state) with:

* name, roles, work functions and current crews;
* state and since-when from `scouter_state` (T7.11), with the `stale` flag (`scouterstate.STALE_SQL`). A
  scouter whose phone never reported reads `off_shift` with `since: null`;
* position per D1: a `live` fix only while the org's `live_positions` is on. The phone's own report already
  obeys its settings; the roster checks the tenant setting again so a live fix stored before the setting was
  turned off is not shown, the latest report's place is shown in its stead;
* current session or work order, battery, and the app version of the reporting phone (else their newest one).

`GET /roster?format=geojson` (T7.15) is the same scouters as a GeoJSON FeatureCollection: only those with a
place, as Points, with `age_s` (seconds since the fix) for the map's age ring. The `scouters` tile layer
(`tiles.py`, `SCOUTER_TILE_SQL`) draws the same places for scouters on shift. Neither draws a trail.

`GET /roster/stats?from&to&storm` gives per scouter and in total, over a window (default: the storm's span, or
the last 24 hours):

* seconds in each state, from the state history; the state at the window's start is the last change before it;
* reports, and reports per on-shift hour (only reports made while on shift count towards the rate);
* time from each shift start in the window to the first report of that shift;
* verify turnaround: from the transcript being ready (`session_verification.created_at`) to the scouter's
  submit; timeouts are counted, not timed;
* faults found (filed by them) and faults resolved (moved by them to `remediated`); with `storm`, only that
  storm's faults;
* dispatch messages (T7.16) sent to them in the window, and how many they acknowledged (at any time).

The arithmetic is `compute_stats()`, a pure function over plain rows, tested against golden files like
`kpis.py`. Medians and the 90th percentile are nearest-rank (`kpis._rank`).
"""

from __future__ import annotations

from datetime import datetime, timedelta, timezone
from typing import Annotated, Any, Literal

from fastapi import APIRouter, Depends, Query, Request
from fastapi.responses import JSONResponse

from . import config
from .access import permit
from .db import Principal
from .kpis import STM, _rank, load_storm
from .problems import ApiError
from .scouterstate import STALE_AFTER_S, STALE_SQL, STATES

router = APIRouter(tags=["dispatch"])

CRW = r"^crw_[0-9a-f]{32}$"
DEFAULT_WINDOW = timedelta(hours=24)
MAX_WINDOW = timedelta(days=92)


def _iso(v: datetime | None) -> str | None:
    return v.astimezone(timezone.utc).isoformat().replace("+00:00", "Z") if v else None


# ---- the roster ----------------------------------------------------------------------------------

ROSTER_SQL = f"""
SELECT u.id AS user_id, u.display_name, u.roles, coalesce(ua.work_functions, '{{}}') AS work_functions,
       s.state, s.since, s.reason, s.source, s.position_source, s.last_fix_at, s.battery, s.heartbeat_at,
       s.session_id, s.work_order_id, ST_X(s.position::geometry) AS lon, ST_Y(s.position::geometry) AS lat,
       coalesce({STALE_SQL}, false) AS stale,
       d.id AS device_id, d.app_version,
       lr.lon AS report_lon, lr.lat AS report_lat, lr.created_at AS report_at,
       (SELECT coalesce(jsonb_agg(jsonb_build_object('id', c.id, 'name', c.name, 'lead', m.lead)
                                  ORDER BY c.name, c.id), '[]'::jsonb)
          FROM app.crew_member m JOIN app.crew c ON c.org_id = m.org_id AND c.id = m.crew_id
         WHERE m.user_id = u.id AND m.left_at IS NULL AND c.active) AS crews
FROM app.app_user u
LEFT JOIN app.user_access ua ON ua.org_id = u.org_id AND ua.user_id = u.id
LEFT JOIN app.scouter_state s ON s.org_id = u.org_id AND s.user_id = u.id
LEFT JOIN LATERAL (SELECT dv.id, dv.app_version FROM app.device dv
                   WHERE dv.user_id = u.id AND dv.revoked_at IS NULL
                   ORDER BY (dv.id = s.device_id) DESC NULLS LAST, dv.enrolled_at DESC LIMIT 1) d ON true
LEFT JOIN LATERAL (SELECT ST_X(r.geom::geometry) AS lon, ST_Y(r.geom::geometry) AS lat, r.created_at
                   FROM app.report r WHERE r.user_id = u.id AND r.geom IS NOT NULL
                   ORDER BY r.created_at DESC LIMIT 1) lr ON s.position_source = 'live'
WHERE u.status = 'active' AND ('field_worker' = ANY (u.roles) OR s.user_id IS NOT NULL)
  AND (%(crew)s::text IS NULL OR EXISTS (SELECT 1 FROM app.crew_member m
                                          WHERE m.user_id = u.id AND m.crew_id = %(crew)s AND m.left_at IS NULL))
ORDER BY u.display_name, u.id"""


async def live_positions_on(conn, org_id) -> bool:
    """The tenant's `live_positions` (lower layers may only turn it off, and the phone's report obeys those)."""
    return bool(config.merge(await config.layers_for(conn, org_id)).settings["live_positions"])


def scouter_view(r: dict, live_ok: bool) -> dict[str, Any]:
    psource, lon, lat, fix_at = r["position_source"] or "none", r["lon"], r["lat"], r["last_fix_at"]
    if psource == "live" and not live_ok:   # stored before the setting went off: show the last report's place
        if r["report_lon"] is None:
            psource, lon, lat, fix_at = "none", None, None, None
        else:
            psource, lon, lat, fix_at = "last_report", r["report_lon"], r["report_lat"], r["report_at"]
    return {
        "user_id": str(r["user_id"]), "display_name": r["display_name"], "roles": list(r["roles"]),
        "work_functions": sorted(r["work_functions"]), "crews": r["crews"],
        "state": r["state"] or "off_shift", "since": _iso(r["since"]), "reason": r["reason"],
        "source": r["source"], "stale": bool(r["stale"]),
        "position_source": psource, "position": None if lon is None else {"lat": lat, "lon": lon},
        "last_fix_at": _iso(fix_at), "battery": r["battery"], "heartbeat_at": _iso(r["heartbeat_at"]),
        "session_id": r["session_id"], "work_order_id": r["work_order_id"],
        "device_id": str(r["device_id"]) if r["device_id"] else None, "app_version": r["app_version"],
    }


# The `scouters` tile layer (T7.15): scouters on shift with a place, under the same D1 rule as the roster.
# `%(live_ok)s` is the tenant's `live_positions`; a live fix stored before it went off gives way to the
# latest report's place. `age_s` is the fix's age, for the map's age ring.
SCOUTER_TILE_SQL = f"""
SELECT q.*, q.fix_ts::text AS fix_at, round(extract(epoch FROM now() - q.fix_ts))::int AS age_s FROM (
  SELECT s.user_id::text AS user_id, u.display_name, s.state, coalesce({STALE_SQL}, false) AS stale,
         CASE WHEN s.position_source = 'live' AND NOT %(live_ok)s
              THEN CASE WHEN lr.geom IS NULL THEN 'none' ELSE 'last_report' END
              ELSE coalesce(s.position_source, 'none') END AS position_source,
         CASE WHEN s.position_source = 'live' AND NOT %(live_ok)s THEN lr.geom ELSE s.position END AS geom,
         CASE WHEN s.position_source = 'live' AND NOT %(live_ok)s THEN lr.created_at ELSE s.last_fix_at END AS fix_ts
  FROM app.scouter_state s JOIN app.app_user u ON u.org_id = s.org_id AND u.id = s.user_id
  LEFT JOIN LATERAL (SELECT r.geom, r.created_at FROM app.report r
                     WHERE r.user_id = s.user_id AND r.geom IS NOT NULL
                     ORDER BY r.created_at DESC LIMIT 1) lr ON s.position_source = 'live' AND NOT %(live_ok)s
  WHERE u.status = 'active' AND s.state <> 'off_shift') q
WHERE q.geom IS NOT NULL AND {{box:q.geom}}"""


def _age_s(fix_at: str | None, now: datetime) -> int | None:
    return None if fix_at is None else max(0, round((now - datetime.fromisoformat(fix_at.replace("Z", "+00:00")))
                                                    .total_seconds()))


def as_features(body: dict, now: datetime) -> dict[str, Any]:
    """The roster as GeoJSON: scouters with a place, as Points; the rest of each row in `properties`."""
    features = []
    for s in body["scouters"]:
        if s["position"] is None:
            continue
        props = {k: v for k, v in s.items() if k != "position"}
        props["age_s"] = _age_s(s["last_fix_at"], now)
        features.append({"type": "Feature", "id": s["user_id"], "properties": props,
                         "geometry": {"type": "Point", "coordinates": [s["position"]["lon"], s["position"]["lat"]]}})
    return {"type": "FeatureCollection", "as_of": body["as_of"], "stale_after_s": body["stale_after_s"],
            "live_positions": body["live_positions"], "features": features}


@router.get("/roster", operation_id="getRoster")
async def roster(request: Request, p: Principal = Depends(permit("roster.read")),
                 crew_id: Annotated[str | None, Query(pattern=CRW)] = None,
                 off_shift: Annotated[bool, Query()] = True,
                 format: Annotated[Literal["json", "geojson"], Query()] = "json") -> Any:
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        now = (await (await conn.execute("SELECT now() AS t")).fetchone())["t"]
        live_ok = await live_positions_on(conn, p.org_id)
        rows = await (await conn.execute(ROSTER_SQL, {"crew": crew_id})).fetchall()
    scouters = [scouter_view(r, live_ok) for r in rows]
    if not off_shift:
        scouters = [s for s in scouters if s["state"] != "off_shift"]
    by_state = {s: 0 for s in STATES}
    for s in scouters:
        by_state[s["state"]] += 1
    body = {
        "as_of": _iso(now), "stale_after_s": STALE_AFTER_S, "live_positions": live_ok,
        "summary": {"scouters": len(scouters), "on_shift": len(scouters) - by_state["off_shift"],
                    "stale": sum(1 for s in scouters if s["stale"]), "by_state": by_state},
        "scouters": scouters,
    }
    if format == "geojson":
        return JSONResponse(as_features(body, now), media_type="application/geo+json",
                            headers={"Cache-Control": "no-store"})
    return body


# ---- statistics ----------------------------------------------------------------------------------


def _timing(values: list[float]) -> dict[str, Any]:
    v = sorted(values)
    return {"count": len(v), "median_s": _rank(v, 0.5) if v else None, "p90_s": _rank(v, 0.9) if v else None}


def _messages(rows: list[dict]) -> dict[str, Any]:
    acked = sum(1 for r in rows if r["acknowledged"])
    return {"received": len(rows), "acknowledged": acked,
            "acknowledged_share": round(acked / len(rows), 2) if rows else None}


def _scouter(user: dict, events: list[dict], reports: list[datetime], checks: list[dict], found: int,
             resolved: int, start: datetime, end: datetime, messages: list[dict]) -> tuple[dict, dict]:
    """One scouter's numbers, and the raw samples the totals pool."""
    spent = {s: 0.0 for s in STATES}
    on_shift: list[tuple[datetime, datetime]] = []
    starts: list[tuple[datetime, datetime]] = []   # (shift start, its end or the window's)
    before = [e for e in events if e["at"] < start]
    inside = [e for e in events if start <= e["at"] < end]
    state, since = (before[-1]["state"], start) if before else (None, None)
    for e in inside + [None]:
        t = e["at"] if e else end
        if state is not None:
            spent[state] += (t - since).total_seconds()
            if state != "off_shift":
                on_shift.append((since, t))
        if e is None:
            break
        if e["state"] != "off_shift" and e["prev_state"] in (None, "off_shift"):
            starts.append((e["at"], end))
        elif e["state"] == "off_shift" and starts and starts[-1][1] == end:
            starts[-1] = (starts[-1][0], e["at"])
        state, since = e["state"], e["at"]

    first = []
    for s, until in starts:
        made = [r for r in reports if s <= r < until]
        if made:
            first.append((min(made) - s).total_seconds())
    on_shift_s = sum((b - a).total_seconds() for a, b in on_shift)
    reports_on_shift = sum(1 for r in reports if any(a <= r < b for a, b in on_shift))
    turnaround = [(c["submitted_at"] - c["created_at"]).total_seconds() for c in checks if c["mode"] == "scouter"]
    timed_out = sum(1 for c in checks if c["mode"] == "timeout")
    out = {
        "user_id": user["user_id"], "display_name": user["display_name"],
        "time_in_state_s": {k: round(v) for k, v in spent.items()},
        "on_shift_s": round(on_shift_s),
        "reports": len(reports),
        "reports_per_on_shift_hour": round(reports_on_shift / (on_shift_s / 3600), 2) if on_shift_s else None,
        "shifts": len(starts),
        "first_report_in_shift": {**_timing(first), "shifts_without_report": len(starts) - len(first)},
        "verify_turnaround": {**_timing(turnaround), "timed_out": timed_out},
        "messages": _messages(messages),
        "faults_found": found, "faults_resolved": resolved,
    }
    return out, {"spent": spent, "on_shift_s": on_shift_s, "reports_on_shift": reports_on_shift, "first": first,
                 "turnaround": turnaround}


def compute_stats(window: dict, users: list[dict], events: list[dict], reports: list[dict], checks: list[dict],
                  found: list[dict], resolved: list[dict], messages: list[dict]) -> dict:
    """Roster statistics from plain rows.

    window: from, to (the end of what has happened: never after now), storm_event_id.
    users: user_id, display_name. events: user_id, at, state, prev_state (the window's, and each scouter's
    last one before it). reports: user_id, created_at (in the window). checks: user_id, created_at,
    submitted_at, mode (submitted in the window). found, resolved: user_id (one row per fault).
    messages: user_id, acknowledged (one row per dispatch message received in the window).
    """
    start, end = window["from"], window["to"]
    by_user = lambda rows: {u["user_id"]: [r for r in rows if r["user_id"] == u["user_id"]] for u in users}  # noqa: E731
    ev, rp, ck, ms = by_user(events), by_user(reports), by_user(checks), by_user(messages)
    scouters, pooled = [], []
    for u in sorted(users, key=lambda u: (u["display_name"], u["user_id"])):
        one, raw = _scouter(u, sorted(ev[u["user_id"]], key=lambda e: e["at"]),
                            [r["created_at"] for r in rp[u["user_id"]]], ck[u["user_id"]],
                            sum(1 for f in found if f["user_id"] == u["user_id"]),
                            sum(1 for f in resolved if f["user_id"] == u["user_id"]), start, end,
                            ms[u["user_id"]])
        scouters.append(one)
        pooled.append(raw)
    on_shift_s = sum(r["on_shift_s"] for r in pooled)
    totals = {
        "scouters": len(scouters),
        "time_in_state_s": {s: round(sum(r["spent"][s] for r in pooled)) for s in STATES},
        "on_shift_s": round(on_shift_s),
        "reports": sum(s["reports"] for s in scouters),
        "reports_per_on_shift_hour": (round(sum(r["reports_on_shift"] for r in pooled) / (on_shift_s / 3600), 2)
                                      if on_shift_s else None),
        "shifts": sum(s["shifts"] for s in scouters),
        "first_report_in_shift": {
            **_timing([x for r in pooled for x in r["first"]]),
            "shifts_without_report": sum(s["first_report_in_shift"]["shifts_without_report"]
                                         for s in scouters)},
        "verify_turnaround": {**_timing([x for r in pooled for x in r["turnaround"]]),
                              "timed_out": sum(s["verify_turnaround"]["timed_out"] for s in scouters)},
        "messages": _messages([m for u in users for m in ms[u["user_id"]]]),
        "faults_found": sum(s["faults_found"] for s in scouters),
        "faults_resolved": sum(s["faults_resolved"] for s in scouters),
    }
    return {"from": _iso(start), "to": _iso(end), "storm_event_id": window.get("storm_event_id"),
            "totals": totals, "scouters": scouters}


@router.get("/roster/stats", operation_id="getRosterStats")
async def roster_stats(request: Request, p: Principal = Depends(permit("roster.read")),
                       from_: Annotated[datetime | None, Query(alias="from")] = None,
                       to: Annotated[datetime | None, Query()] = None,
                       storm: Annotated[str | None, Query(pattern=STM)] = None) -> dict[str, Any]:
    for v in (from_, to):
        if v is not None and v.tzinfo is None:
            raise ApiError(422, "naive_datetime", "`from` and `to` need a UTC offset")
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        now = (await (await conn.execute("SELECT now() AS t")).fetchone())["t"]
        s = await load_storm(conn, storm) if storm else None
        end = to or (s["ended_at"] if s and s["ended_at"] else now)
        start = from_ or (s["started_at"] if s else end - DEFAULT_WINDOW)
        if start >= end:
            raise ApiError(422, "bad_window", "`from` must be before `to`")
        if end - start > MAX_WINDOW:
            raise ApiError(422, "window_too_long", "at most 92 days")
        end = min(end, now)   # nothing after now has happened yet
        start = min(start, end)
        args = {"from": start, "to": end, "storm": storm}
        users = await (await conn.execute(
            """SELECT u.id::text AS user_id, u.display_name FROM app.app_user u
               WHERE (u.status = 'active' AND 'field_worker' = ANY (u.roles))
                  OR EXISTS (SELECT 1 FROM app.scouter_state_event e
                             WHERE e.user_id = u.id AND e.at >= %(from)s AND e.at < %(to)s)
                  OR EXISTS (SELECT 1 FROM app.report r
                             WHERE r.user_id = u.id AND r.created_at >= %(from)s AND r.created_at < %(to)s)""",
            args)).fetchall()
        events = await (await conn.execute(
            """SELECT user_id::text, at, state, prev_state FROM app.scouter_state_event
               WHERE at >= %(from)s AND at < %(to)s ORDER BY at, id""", args)).fetchall()
        prior = await (await conn.execute(   # each scouter's state as the window opens
            """SELECT DISTINCT ON (user_id) user_id::text, at, state, prev_state FROM app.scouter_state_event
               WHERE at < %(from)s ORDER BY user_id, at DESC, id DESC""", args)).fetchall()
        reports = await (await conn.execute(
            """SELECT user_id::text, created_at FROM app.report
               WHERE created_at >= %(from)s AND created_at < %(to)s""", args)).fetchall()
        checks = await (await conn.execute(
            """SELECT user_id::text, created_at, submitted_at, mode FROM app.session_verification
               WHERE submitted_at >= %(from)s AND submitted_at < %(to)s""", args)).fetchall()
        found = await (await conn.execute(
            """SELECT identified_by::text AS user_id FROM app.hazard_flag
               WHERE created_at >= %(from)s AND created_at < %(to)s
                 AND (%(storm)s::text IS NULL OR storm_event_id = %(storm)s)""", args)).fetchall()
        resolved = await (await conn.execute(
            """SELECT r.actor::text AS user_id FROM app.hazard_flag_revision r
               JOIN app.hazard_flag f ON f.org_id = r.org_id AND f.id = r.flag_id
               WHERE r.to_status = 'remediated' AND r.created_at >= %(from)s AND r.created_at < %(to)s
                 AND (%(storm)s::text IS NULL OR f.storm_event_id = %(storm)s)""", args)).fetchall()
        messages = await (await conn.execute(
            """SELECT r.user_id::text, r.acknowledged_at IS NOT NULL AS acknowledged FROM app.message_receipt r
               JOIN app.dispatch_message m ON m.org_id = r.org_id AND m.id = r.message_id
               WHERE m.created_at >= %(from)s AND m.created_at < %(to)s""", args)).fetchall()
    return compute_stats({"from": start, "to": end, "storm_event_id": storm}, [dict(u) for u in users],
                         [dict(e) for e in [*prior, *events]], [dict(r) for r in reports], [dict(c) for c in checks],
                         [dict(f) for f in found], [dict(r) for r in resolved], [dict(m) for m in messages])
