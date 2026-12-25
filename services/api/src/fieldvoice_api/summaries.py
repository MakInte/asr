"""Fault summaries by area and by user (plan 5.1; SRV-RPT-1..3, T6.27).

* `GET /fault-summaries/areas?by=zone|territory|circuit`: faults per patrol zone (of one storm event),
  per territory, or per circuit (the fault's asset's nearest `circuit`/`feeder` ancestor), each with counts
  by status and severity, plus the faults in no area. Zones and territories may overlap, so the areas'
  totals can add up to more than `total`.
* `POST /fault-summaries/area`: the same counts for a polygon the caller draws, with the faults in it.
  POST only because a polygon does not fit in a URL; it changes nothing.
* `GET /fault-summaries/users`: per user, faults identified (filed), resolved (moved to `remediated`)
  and verified (moved to `verified`) in the window.

Every summary leaves out duplicates. `storm_event_id` narrows to one storm; without it, faults of exercise
storms (plan 6.8) are left out, so a drill never shows up in real numbers. `from`/`to` narrow by when a
fault was filed (for resolved and verified: when that change was made).
"""

from __future__ import annotations

from datetime import datetime
from typing import Annotated, Any, Literal

from fastapi import APIRouter, Depends, Query, Request
from pydantic import AwareDatetime, Field

from .access import permit
from .db import Principal
from .faults import _Closed, parse
from .kpis import SEVERITIES, STATUSES
from .patrol import GEOM_SQL, _geom_ok, polygons
from .priority import CIRCUIT_TYPES
from .problems import ApiError, not_found
from .sessions import read_json

router = APIRouter(tags=["summaries"])

STM = r"^stm_[0-9a-f]{32}$"
COUNTED = tuple(s for s in STATUSES if s != "duplicate")
MAX_LISTED = 1000

# The faults a summary counts. Parameters: storm, from, to.
BASE = """SELECT f.id, f.status, f.severity, f.hazard_type, f.geom, f.asset_id, f.identified_by, f.created_at
          FROM app.hazard_flag f LEFT JOIN app.storm_event s ON s.id = f.storm_event_id
          WHERE f.status <> 'duplicate'
            AND (%(storm)s::text IS NULL OR f.storm_event_id = %(storm)s)
            AND (%(storm)s::text IS NOT NULL OR s.exercise IS NOT TRUE)
            AND (%(from)s::timestamptz IS NULL OR f.created_at >= %(from)s)
            AND (%(to)s::timestamptz IS NULL OR f.created_at < %(to)s)"""

# The circuit of a fault: its asset's nearest ancestor (or itself) of a circuit type.
CIRCUIT = f"""LEFT JOIN LATERAL (
  WITH RECURSIVE up(id, asset_type, name, external_id, parent_id, depth) AS (
    SELECT a.id, a.asset_type, a.name, a.external_id, a.parent_id, 0 FROM app.asset a WHERE a.id = f.asset_id
    UNION ALL
    SELECT a.id, a.asset_type, a.name, a.external_id, a.parent_id, up.depth + 1
    FROM app.asset a JOIN up ON a.id = up.parent_id WHERE up.depth < 32)
  SELECT up.id, coalesce(up.name, up.external_id) AS name FROM up
  WHERE up.asset_type IN ({', '.join(repr(t) for t in CIRCUIT_TYPES)}) ORDER BY up.depth LIMIT 1) c ON true"""


def counts(rows: list[dict]) -> dict:
    """{total, by_status, by_severity} from rows of (status, severity, n); every key present, zeros included."""
    by_status = dict.fromkeys(COUNTED, 0)
    by_severity = dict.fromkeys(SEVERITIES, 0)
    for r in rows:
        by_status[r["status"]] += r["n"]
        by_severity[r["severity"]] += r["n"]
    return {"total": sum(by_status.values()), "by_status": by_status, "by_severity": by_severity}


def _iso(v: datetime | None) -> str | None:
    return v.isoformat() if v else None


async def _scope(conn, storm_event_id: str | None, start: datetime | None, end: datetime | None) -> dict:
    if start and end and end <= start:
        raise ApiError(400, "invalid_request", "`to` must be after `from`")
    exercise = None
    if storm_event_id:
        row = await (await conn.execute("SELECT exercise FROM app.storm_event WHERE id = %s",
                                        (storm_event_id,))).fetchone()
        if row is None:
            raise not_found("no such storm event")
        exercise = row["exercise"]
    return {"params": {"storm": storm_event_id, "from": start, "to": end},
            "echo": {"storm_event_id": storm_event_id, "exercise": exercise, "from": _iso(start), "to": _iso(end)}}


@router.get("/fault-summaries/areas", operation_id="getFaultSummaryByArea")
async def by_area(request: Request, by: Literal["zone", "territory", "circuit"],
                  p: Principal = Depends(permit("summary.read")),
                  storm_event_id: Annotated[str | None, Query(pattern=STM)] = None,
                  start: Annotated[AwareDatetime | None, Query(alias="from")] = None,
                  end: Annotated[AwareDatetime | None, Query(alias="to")] = None):
    if by == "zone" and not storm_event_id:
        raise ApiError(400, "invalid_request", "patrol zones belong to a storm event: give `storm_event_id`")
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        scope = await _scope(conn, storm_event_id, start, end)
        prm = scope["params"]
        if by == "circuit":
            area_sql = f"""SELECT c.id AS area_id, c.name AS area_name, f.status, f.severity, count(*) AS n
                           FROM ({BASE}) f {CIRCUIT} GROUP BY 1, 2, 3, 4"""
        else:
            table, extra = (("app.patrol_zone", "AND z.storm_event_id = %(storm)s") if by == "zone"
                            else ("app.territory", ""))
            area_sql = f"""SELECT z.id AS area_id, z.name AS area_name, f.status, f.severity, count(*) AS n
                           FROM ({BASE}) f JOIN {table} z ON ST_Covers(z.geom, f.geom) {extra}
                           GROUP BY 1, 2, 3, 4
                           UNION ALL
                           SELECT NULL, NULL, f.status, f.severity, count(*) FROM ({BASE}) f
                           WHERE NOT EXISTS (SELECT 1 FROM {table} z WHERE ST_Covers(z.geom, f.geom) {extra})
                           GROUP BY 3, 4"""
        rows = await (await conn.execute(area_sql, prm)).fetchall()
        total = await (await conn.execute(f"SELECT f.status, f.severity, count(*) AS n FROM ({BASE}) f GROUP BY 1, 2",
                                          prm)).fetchall()
    areas: dict[str, dict] = {}
    for r in rows:
        if r["area_id"] is not None:
            areas.setdefault(r["area_id"], {"id": r["area_id"], "name": r["area_name"], "rows": []})["rows"].append(r)
    listed = sorted(({"id": a["id"], "name": a["name"], **counts(a["rows"])} for a in areas.values()),
                    key=lambda a: (-a["total"], a["name"] or "", a["id"]))
    return {"by": by, **scope["echo"], **counts(total), "areas": listed,
            "outside": counts([r for r in rows if r["area_id"] is None])}


class AreaBody(_Closed):
    area: dict[str, Any]
    storm_event_id: Annotated[str, Field(pattern=STM)] | None = None
    start: Annotated[AwareDatetime | None, Field(alias="from")] = None
    end: Annotated[AwareDatetime | None, Field(alias="to")] = None
    limit: Annotated[int, Field(ge=1, le=MAX_LISTED)] = 200


@router.post("/fault-summaries/area", operation_id="getFaultSummaryForPolygon")
async def in_polygon(request: Request, p: Principal = Depends(permit("summary.read"))):
    body: AreaBody = parse(AreaBody, await read_json(request, 1024 * 1024))
    geojson = polygons(body.area)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        await _geom_ok(conn, geojson)
        scope = await _scope(conn, body.storm_event_id, body.start, body.end)
        prm = {**scope["params"], "area": geojson, "limit": body.limit}
        inside = f"FROM ({BASE}) f WHERE ST_Covers({GEOM_SQL.replace('%s', '%(area)s')}, f.geom)"
        rows = await (await conn.execute(f"SELECT f.status, f.severity, count(*) AS n {inside} GROUP BY 1, 2",
                                         prm)).fetchall()
        faults = await (await conn.execute(
            f"""SELECT f.id, f.status, f.severity, f.hazard_type, f.created_at,
                       ST_X(f.geom::geometry) AS lon, ST_Y(f.geom::geometry) AS lat
                {inside} ORDER BY f.created_at DESC, f.id LIMIT %(limit)s""", prm)).fetchall()
    summary = counts(rows)
    return {**scope["echo"], **summary,
            "faults": [{"id": f["id"], "status": f["status"], "severity": f["severity"],
                        "hazard_type": f["hazard_type"], "created_at": f["created_at"].isoformat(),
                        "lon": f["lon"], "lat": f["lat"]} for f in faults],
            "truncated": summary["total"] > len(faults)}


@router.get("/fault-summaries/users", operation_id="getFaultSummaryByUser")
async def by_user(request: Request, p: Principal = Depends(permit("summary.read")),
                  storm_event_id: Annotated[str | None, Query(pattern=STM)] = None,
                  start: Annotated[AwareDatetime | None, Query(alias="from")] = None,
                  end: Annotated[AwareDatetime | None, Query(alias="to")] = None):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        scope = await _scope(conn, storm_event_id, start, end)
        prm = scope["params"]
        # Resolved and verified go by when the change was made, so the fault itself is not narrowed by `from`/`to`.
        changed = BASE.replace("AND (%(from)s::timestamptz IS NULL OR f.created_at >= %(from)s)", "") \
                      .replace("AND (%(to)s::timestamptz IS NULL OR f.created_at < %(to)s)", "")
        rows = await (await conn.execute(
            f"""WITH filed AS (SELECT f.identified_by AS user_id, count(*) AS n FROM ({BASE}) f GROUP BY 1),
                     moved AS (SELECT r.actor AS user_id, r.to_status, count(*) AS n
                               FROM app.hazard_flag_revision r JOIN ({changed}) f ON f.id = r.flag_id
                               WHERE r.to_status IN ('remediated', 'verified')
                                 AND (%(from)s::timestamptz IS NULL OR r.created_at >= %(from)s)
                                 AND (%(to)s::timestamptz IS NULL OR r.created_at < %(to)s)
                               GROUP BY 1, 2),
                     who AS (SELECT user_id FROM filed UNION SELECT user_id FROM moved)
                SELECT w.user_id, u.display_name,
                       coalesce((SELECT n FROM filed WHERE filed.user_id = w.user_id), 0) AS identified,
                       coalesce((SELECT sum(n) FROM moved m WHERE m.user_id = w.user_id
                                 AND m.to_status = 'remediated'), 0) AS resolved,
                       coalesce((SELECT sum(n) FROM moved m WHERE m.user_id = w.user_id
                                 AND m.to_status = 'verified'), 0) AS verified
                FROM who w LEFT JOIN app.app_user u ON u.id = w.user_id
                ORDER BY identified DESC, resolved DESC, u.display_name, w.user_id""", prm)).fetchall()
    users = [{"user_id": str(r["user_id"]), "display_name": r["display_name"], "identified": int(r["identified"]),
              "resolved": int(r["resolved"]), "verified": int(r["verified"])} for r in rows]
    return {**scope["echo"], "users": users,
            "totals": {k: sum(u[k] for u in users) for k in ("identified", "resolved", "verified")}}
