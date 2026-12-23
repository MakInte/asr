"""The dispatcher's queue and each fault's priority (plan 4.1, 4.4, 4.5).

`GET /queue`: faults filtered by storm event, territory, status, severity and hazard type, each with its
priority score (priority.py) and the work order it is on, most urgent first. The dashboard refreshes it
when a `hazard_flag` or `work_order` event arrives on its stream. Only supervisors, admins and auditors.

`GET /hazard-flags/{fid}/priority`: one fault's score, reasons and missing inputs.
"""

from __future__ import annotations

from typing import Annotated, Literal

from fastapi import APIRouter, Depends, Path, Query, Request

from . import priority
from .access import permit
from .db import Principal
from .faults import OPEN, render
from .problems import not_found

router = APIRouter(tags=["triage"])

FLT = r"^flt_[0-9a-f]{32}$"
Status = Literal["reported", "assigned", "in_progress", "remediated", "verified", "cancelled", "duplicate"]
Severity = Literal["info", "low", "medium", "high", "critical"]
QUEUE_LIMIT = 500

COLS = """f.id, f.version, f.hazard_type, f.severity, f.status, ST_X(f.geom::geometry) AS lon,
          ST_Y(f.geom::geometry) AS lat, f.note, f.report_id, f.duplicate_of, f.group_id, f.identified_by, f.resolved_by,
          f.verified_by, f.create_sha256, f.created_at, f.updated_at, f.asset_id, f.storm_event_id"""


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
                sort: Literal["priority", "newest", "oldest"] = "priority",
                limit: Annotated[int, Query(ge=1, le=QUEUE_LIMIT)] = 200):
    """Open faults by default (`status` repeats to choose others)."""
    statuses = list(status or OPEN)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            f"""SELECT {COLS}, w.id AS work_order_id, w.crew_id, w.etr
                FROM app.hazard_flag f
                LEFT JOIN LATERAL (SELECT wo.id, wo.crew_id, wo.etr FROM app.work_order_flag x
                                   JOIN app.work_order wo ON wo.id = x.work_order_id
                                   WHERE x.flag_id = f.id AND wo.status NOT IN ('cancelled')
                                   ORDER BY wo.created_at DESC LIMIT 1) w ON true
                WHERE f.status = ANY(%(statuses)s)
                  AND (%(storm)s::text IS NULL OR f.storm_event_id = %(storm)s)
                  AND (%(sev)s::text[] IS NULL OR f.severity = ANY(%(sev)s))
                  AND (%(ht)s::text IS NULL OR f.hazard_type = %(ht)s)
                  AND (%(ter)s::text IS NULL OR EXISTS (SELECT 1 FROM app.territory t
                                                         WHERE t.id = %(ter)s AND ST_Covers(t.geom, f.geom)))
                ORDER BY f.created_at {'ASC' if sort == 'oldest' else 'DESC'} LIMIT %(limit)s""",
            {"statuses": statuses, "storm": storm_event_id, "sev": severity, "ht": hazard_type, "ter": territory_id,
             "limit": QUEUE_LIMIT if sort == "priority" else limit})).fetchall()
        items = []
        for r in rows:
            pr = priority.score(await priority.gather(conn, r))
            items.append({**render(r, p.user_id), "asset_id": r["asset_id"], "storm_event_id": r["storm_event_id"],
                          "work_order": None if r["work_order_id"] is None else {
                              "id": r["work_order_id"], "crew_id": r["crew_id"],
                              "etr": r["etr"].isoformat() if r["etr"] else None},
                          "priority": pr.as_dict()})
    if sort == "priority":
        items.sort(key=lambda i: (-i["priority"]["score"], i["created_at"]))
        items = items[:limit]
    return {"flags": items, "count": len(items)}
