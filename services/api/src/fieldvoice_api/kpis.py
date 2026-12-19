"""KPIs and the fault funnel for one storm event (plan 4.7).

`GET /storm-events/{storm_id}/kpis` gives, as of a moment (default: now, or the storm's end if it is closed):

* faults by status and open faults by severity, with each fault's status taken from its history as of
  that moment, so a replay at an earlier time gives the numbers the dashboard showed then;
* the funnel: how many faults reached each stage from `reported` to `verified` (duplicates left out);
* time in each status: count, median and 90th percentile of finished spells, plus how many are still in
  it and the oldest of those;
* work orders by status (their current status; those opened after the moment are left out);
* reports in the storm's time window, by review state;
* customers still out, only ever as a labelled estimate: the latest imported customer count of each asset
  that has an open fault, skipping an asset whose parent is already counted. It has no outage system
  behind it, so it says what it is built from and what it is missing.

The arithmetic is `compute()`, a pure function over plain rows, so it is tested against golden files
without a database. Exercise storms (plan 6.8) still get their own KPIs, marked `exercise`, so a drill
can be run end to end; reports tied to an exercise storm's faults are left out of every other storm's
numbers.
"""

from __future__ import annotations

import math
from collections import Counter
from datetime import datetime, timezone
from typing import Annotated, Any

from fastapi import APIRouter, Depends, Path, Query, Request

from .access import permit
from .db import Principal
from .problems import not_found

router = APIRouter(tags=["triage"])

STM = r"^stm_[0-9a-f]{32}$"
STATUSES = ("reported", "assigned", "in_progress", "remediated", "verified", "cancelled", "duplicate")
OPEN = ("reported", "assigned", "in_progress")
STAGES = ("reported", "assigned", "in_progress", "remediated", "verified")
SEVERITIES = ("critical", "high", "medium", "low", "info")
WO_STATUSES = ("open", "assigned", "in_progress", "complete", "cancelled")
REVIEW_STATES = ("machine_draft", "pending_review", "confirmed", "auto_accepted", "withdrawn")
TIMED = ("reported", "assigned", "in_progress", "remediated")

ESTIMATE_LABEL = ("Estimate: latest imported customer counts of the assets with an open fault. Not from an "
                  "outage management system; faults with no asset are not counted.")


# A storm's reports: those made in its time window (reports carry no storm id), less any tied to an
# exercise storm's fault when the storm itself is real (plan 6.8). Parameters: storm_params().
STORM_REPORTS = """r.created_at >= %(start)s AND (%(end)s::timestamptz IS NULL OR r.created_at <= %(end)s)
  AND (%(exercise)s OR NOT EXISTS (SELECT 1 FROM app.hazard_flag f JOIN app.storm_event s ON s.id = f.storm_event_id
                                   WHERE f.report_id = r.id AND s.exercise))"""


def storm_params(storm: dict) -> dict:
    return {"start": storm["started_at"], "end": storm["ended_at"], "exercise": storm["exercise"]}


async def load_storm(conn, storm_id: str) -> dict:
    storm = await (await conn.execute(
        "SELECT id, name, status, exercise, started_at, ended_at FROM app.storm_event WHERE id = %s",
        (storm_id,))).fetchone()
    if storm is None:
        raise not_found("no such storm event")
    return storm


def _iso(v: datetime | None) -> str | None:
    return v.astimezone(timezone.utc).isoformat().replace("+00:00", "Z") if v else None


def _rank(sorted_values: list[float], q: float) -> float:
    """Nearest-rank percentile: always one of the values, so golden files don't depend on interpolation."""
    return sorted_values[max(1, math.ceil(round(len(sorted_values) * q, 9))) - 1]


def compute(storm: dict, flags: list[dict], revisions: list[dict], work_orders: list[dict], reports: list[dict],
            assets: dict[str, dict], as_of: datetime) -> dict:
    """KPIs from plain rows.

    flags: id, severity, asset_id, created_at. revisions: flag_id, version, to_status, created_at.
    work_orders: status, created_at. reports: review_state, urgent, created_at.
    assets: asset_id -> {customers (int or None), as_of (date or None), ancestors: [asset ids, nearest first]}.
    """
    flags = [f for f in flags if f["created_at"] <= as_of]
    history: dict[str, list[dict]] = {}
    for r in sorted(revisions, key=lambda r: (r["flag_id"], r["version"])):
        if r["created_at"] <= as_of:
            history.setdefault(r["flag_id"], []).append(r)

    status_of: dict[str, str] = {}
    by_status = Counter({s: 0 for s in STATUSES})
    reached = Counter({s: 0 for s in STAGES})
    spells: dict[str, list[float]] = {s: [] for s in TIMED}
    ongoing: dict[str, list[float]] = {s: [] for s in TIMED}
    for f in flags:
        h = history.get(f["id"]) or [{"to_status": "reported", "created_at": f["created_at"]}]
        status_of[f["id"]] = h[-1]["to_status"]
        by_status[h[-1]["to_status"]] += 1
        seen = {x["to_status"] for x in h}
        if "duplicate" not in seen:
            top = max((STAGES.index(s) for s in seen if s in STAGES), default=0)
            for s in STAGES[:top + 1]:
                reached[s] += 1
        for cur, nxt in zip(h, h[1:] + [None]):
            if cur["to_status"] not in TIMED:
                continue
            end = nxt["created_at"] if nxt else as_of
            (spells if nxt else ongoing)[cur["to_status"]].append((end - cur["created_at"]).total_seconds())

    open_flags = [f for f in flags if status_of[f["id"]] in OPEN]
    funnel_base = reached["reported"]
    time_in_status = {}
    for s in TIMED:
        done = sorted(spells[s])
        time_in_status[s] = {
            "finished": len(done),
            "median_seconds": _rank(done, 0.5) if done else None,
            "p90_seconds": _rank(done, 0.9) if done else None,
            "current": len(ongoing[s]),
            "oldest_current_seconds": max(ongoing[s]) if ongoing[s] else None,
        }

    wo = [w for w in work_orders if w["created_at"] <= as_of]
    reps = [r for r in reports if r["created_at"] <= as_of]
    return {
        "storm_event": {k: (_iso(v) if isinstance(v, datetime) else v) for k, v in storm.items()},
        "as_of": _iso(as_of),
        "exercise": bool(storm.get("exercise")),
        "faults": {
            "total": len(flags),
            "open": len(open_flags),
            "by_status": dict(by_status),
            "open_by_severity": {s: sum(1 for f in open_flags if f["severity"] == s) for s in SEVERITIES},
        },
        "funnel": [{"stage": s, "reached": reached[s],
                    "share": round(reached[s] / funnel_base, 4) if funnel_base else None} for s in STAGES],
        "time_in_status": time_in_status,
        "work_orders": {"total": len(wo), "by_status": {s: sum(1 for w in wo if w["status"] == s)
                                                         for s in WO_STATUSES}},
        "reports": {"total": len(reps), "urgent": sum(1 for r in reps if r["urgent"]),
                    "by_review_state": {s: sum(1 for r in reps if r["review_state"] == s) for s in REVIEW_STATES}},
        "customers_out": customers_out(open_flags, assets),
    }


def customers_out(open_flags: list[dict], assets: dict[str, dict]) -> dict:
    with_asset = {f["asset_id"] for f in open_flags if f["asset_id"]}
    # An asset fed by another asset that also has an open fault is already inside that one's count.
    top = {a for a in with_asset if not set(assets.get(a, {}).get("ancestors", [])) & with_asset}
    counted = sorted(a for a in top if assets.get(a, {}).get("customers") is not None)
    uncounted = sorted(top - set(counted))
    dates = [assets[a]["as_of"] for a in counted if assets[a].get("as_of")]
    missing = []
    if no_asset := sum(1 for f in open_flags if not f["asset_id"]):
        missing.append({"input": "fault_asset", "count": no_asset,
                        "detail": "open faults not tied to an asset"})
    if uncounted:
        missing.append({"input": "customer_count", "count": len(uncounted),
                        "detail": "assets with an open fault and no imported customer count"})
    return {
        "kind": "estimate",
        "label": ESTIMATE_LABEL,
        "value": sum(assets[a]["customers"] for a in counted) if counted else None,
        "assets_counted": len(counted),
        "assets_nested": len(with_asset) - len(top),
        "counts_as_of": {"oldest": min(dates).isoformat(), "newest": max(dates).isoformat()} if dates else None,
        "missing": missing,
    }


@router.get("/storm-events/{storm_id}/kpis", operation_id="getStormKpis")
async def storm_kpis(storm_id: Annotated[str, Path(pattern=STM)], request: Request,
                     p: Principal = Depends(permit("kpi.read")),
                     as_of: Annotated[datetime | None, Query()] = None) -> dict[str, Any]:
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        storm = await load_storm(conn, storm_id)
        now = (await (await conn.execute("SELECT now() AS t")).fetchone())["t"]   # the clock the rows use
        moment = as_of or min(now, storm["ended_at"] or now)
        if moment.tzinfo is None:
            moment = moment.replace(tzinfo=timezone.utc)
        return await storm_kpis_at(conn, storm, moment)


async def storm_kpis_at(conn, storm: dict, moment: datetime) -> dict[str, Any]:
    """The KPIs of a loaded storm as they stood at `moment` (also used by the storm summary PDF)."""
    storm_id = storm["id"]
    flags = await (await conn.execute(
        "SELECT id, severity, asset_id, created_at FROM app.hazard_flag WHERE storm_event_id = %s",
        (storm_id,))).fetchall()
    revisions = await (await conn.execute(
        """SELECT r.flag_id, r.version, r.to_status, r.created_at FROM app.hazard_flag_revision r
           JOIN app.hazard_flag f ON f.id = r.flag_id WHERE f.storm_event_id = %s""",
        (storm_id,))).fetchall()
    work_orders = await (await conn.execute(
        "SELECT status, created_at FROM app.work_order WHERE storm_event_id = %s", (storm_id,))).fetchall()
    reports = await (await conn.execute(
        f"SELECT r.review_state, r.urgent, r.created_at FROM app.report r WHERE {STORM_REPORTS}",
        storm_params(storm))).fetchall()
    assets = {r["id"]: {"customers": r["customers"], "as_of": r["as_of"], "ancestors": r["ancestors"]}
              for r in await (await conn.execute(
                  """WITH RECURSIVE up AS (
                       SELECT a.id AS start, a.parent_id, 1 AS depth FROM app.asset a
                       WHERE a.id IN (SELECT asset_id FROM app.hazard_flag
                                      WHERE storm_event_id = %s AND asset_id IS NOT NULL)
                       UNION ALL
                       SELECT up.start, a.parent_id, up.depth + 1 FROM up JOIN app.asset a ON a.id = up.parent_id
                       WHERE up.depth < 32)
                     SELECT s.start AS id, c.customers, c.as_of,
                            coalesce(array_agg(s.parent_id ORDER BY s.depth)
                                     FILTER (WHERE s.parent_id IS NOT NULL), '{}') AS ancestors
                     FROM up s LEFT JOIN app.customer_count c ON c.asset_id = s.start
                     GROUP BY s.start, c.customers, c.as_of""", (storm_id,))).fetchall()}
    return compute(dict(storm), [dict(f) for f in flags], [dict(r) for r in revisions],
                   [dict(w) for w in work_orders], [dict(r) for r in reports], assets, moment)
