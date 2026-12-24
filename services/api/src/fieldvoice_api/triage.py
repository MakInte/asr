"""The dispatcher's queue and each fault's priority (plan 4.1, 4.4, 4.5).

`GET /queue`: faults filtered by storm event, territory, status, severity and hazard type, each with its
priority score (priority.py), the circuit it is on and its work order, most urgent first. `crew=none` keeps
the open faults no crew is on, `crew=silent` those whose crew has given no update for the org's
`attention_crew_update_min` (attention.py says what an update is). `flag_id` gives one fault, whatever its
status: search and the digest link to faults the queue on screen may not hold. The dashboard refreshes it when a
`hazard_flag` or `work_order` event arrives on its stream. Only supervisors, admins and auditors.

`GET /hazard-flags/{fid}/priority`: one fault's score, reasons and missing inputs.
"""

from __future__ import annotations

from datetime import datetime
from typing import Annotated, Literal, get_args

from fastapi import APIRouter, Depends, Path, Query, Request

from . import attention, priority
from .access import permit
from .db import Principal
from .faults import OPEN, render
from .nearby import tenant_setting
from .problems import not_found

router = APIRouter(tags=["triage"])

FLT = r"^flt_[0-9a-f]{32}$"
Status = Literal["reported", "assigned", "in_progress", "remediated", "verified", "cancelled", "duplicate"]
Severity = Literal["info", "low", "medium", "high", "critical"]
QUEUE_LIMIT = 500

COLS = """f.id, f.version, f.hazard_type, f.severity, f.status, ST_X(f.geom::geometry) AS lon,
          ST_Y(f.geom::geometry) AS lat, f.note, f.report_id, f.duplicate_of, f.group_id, f.identified_by, f.resolved_by,
          f.verified_by, f.create_sha256, f.created_at, f.updated_at, f.asset_id, f.storm_event_id"""


def _iso(t: datetime | None) -> str | None:
    return t.isoformat() if t else None


@router.get("/hazard-flags/{fid}/priority", operation_id="getHazardFlagPriority")
async def flag_priority(fid: Annotated[str, Path(pattern=FLT)], request: Request,
                        p: Principal = Depends(permit("triage.read"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(f"SELECT {COLS} FROM app.hazard_flag f WHERE f.id = %s", (fid,))).fetchone()
        if row is None:
            raise not_found("no such fault")
        return {"flag_id": fid, **priority.score(await priority.gather(conn, row)).as_dict()}


@router.get("/queue", operation_id="getQueue")
async def queue(request: Request, p: Principal = Depends(permit("triage.read")),
                storm_event_id: Annotated[str | None, Query(pattern=r"^stm_[0-9a-f]{32}$")] = None,
                territory_id: Annotated[str | None, Query(pattern=r"^ter_[0-9a-f]{32}$")] = None,
                status: Annotated[list[Status] | None, Query()] = None,
                severity: Annotated[list[Severity] | None, Query()] = None,
                hazard_type: Annotated[str | None, Query(pattern=r"^[a-z][a-z0-9_]{0,47}$")] = None,
                crew: Literal["none", "silent"] | None = None,
                flag_id: Annotated[str | None, Query(pattern=FLT)] = None,
                sort: Literal["priority", "newest", "oldest"] = "priority",
                limit: Annotated[int, Query(ge=1, le=QUEUE_LIMIT)] = 200):
    """Open faults by default (`status` repeats to choose others); with `flag_id`, that fault in any status."""
    statuses = list(status or (get_args(Status) if flag_id else OPEN))
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        silent = crew == "silent" and await attention.silent_orders(
            conn, await tenant_setting(conn, p.org_id, "attention_crew_update_min"))
        rows = await (await conn.execute(
            f"""SELECT {COLS}, w.id AS work_order_id, w.crew_id, w.etr
                FROM app.hazard_flag f {attention.WORK_ORDER_SQL}
                WHERE ({attention.CREW_FILTER[crew] if crew else 'true'}) AND f.status = ANY(%(statuses)s)
                  AND (%(flag)s::text IS NULL OR f.id = %(flag)s)
                  AND (%(storm)s::text IS NULL OR f.storm_event_id = %(storm)s)
                  AND (%(sev)s::text[] IS NULL OR f.severity = ANY(%(sev)s))
                  AND (%(ht)s::text IS NULL OR f.hazard_type = %(ht)s)
                  AND (%(ter)s::text IS NULL OR EXISTS (SELECT 1 FROM app.territory t
                                                         WHERE t.id = %(ter)s AND ST_Covers(t.geom, f.geom)))
                ORDER BY f.created_at {'ASC' if sort == 'oldest' else 'DESC'} LIMIT %(limit)s""",
            {"statuses": statuses, "flag": flag_id, "storm": storm_event_id, "sev": severity, "ht": hazard_type, "ter": territory_id, "silent": silent or [],
             "limit": QUEUE_LIMIT if sort == "priority" else limit})).fetchall()
        on = await attention.circuits(conn, (r["asset_id"] for r in rows))
        crews = await attention.crew_updates(conn, (r["work_order_id"] for r in rows))
        items = []
        for r in rows:
            told = crews.get(r["work_order_id"], attention.NO_CREW)
            pr = priority.score(await priority.gather(conn, r))
            items.append({**render(r, p.user_id), "asset_id": r["asset_id"], "storm_event_id": r["storm_event_id"],
                          "work_order": None if r["work_order_id"] is None else {
                              "id": r["work_order_id"], "crew_id": r["crew_id"],
                              "etr": _iso(r["etr"]), "assigned_at": _iso(told["assigned_at"]),
                              "crew_update_at": _iso(told["crew_update_at"])},
                          "circuit": on.get(r["asset_id"]),
                          "priority": pr.as_dict()})
    if sort == "priority":
        items.sort(key=lambda i: (-i["priority"]["score"], i["created_at"]))
        items = items[:limit]
    return {"flags": items, "count": len(items)}
