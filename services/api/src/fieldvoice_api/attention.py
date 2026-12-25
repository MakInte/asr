"""What needs a dispatcher's attention: fixed rules over the open faults, no model and no score.

`GET /attention` answers with one item per thing to look at, worst fault first, then longest waiting. Each
says in words why it is listed and names its records. An item is worked out on every request and never
stored: it goes away when its cause does. The rules, with their org settings (config.py):

* `unassigned`: a critical or high fault with no crew for `attention_unassigned_min`. A fault still open
  after its work order was completed counts too, from when that happened;
* `crew_silent`: a crew on a work order with open faults, and no update from it for
  `attention_crew_update_min`. An update is a change its members made to the fault or the work order, a
  photo of the fault, their phone reporting its state on this job, or any report they sent; before the
  first, the time counts from when the crew got the work order;
* `etr_overdue`: the estimated restore time has passed and faults of the work order are still open;
* `fault_cluster`: `attention_cluster_faults` or more filed within `attention_cluster_window_min` on one
  circuit, or, for faults on no known circuit, each within `attention_cluster_radius_mi` of the next. They
  may share a cause upstream. Not listed once they are all linked together or all on one work order.

"Open" here is reported, assigned or in progress: a remediated fault waits for a sign-off, not a crew.
"""

from __future__ import annotations

import math
from collections import defaultdict
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from typing import Annotated, Any, Iterable

from fastapi import APIRouter, Depends, Query, Request

from . import config
from .access import permit
from .db import Principal
from .faults import MI, OPEN
from .priority import CIRCUIT_TYPES
from .scouterstate import STALE_AFTER_S

router = APIRouter(tags=["triage"])

FAULT_LIMIT, ITEM_LIMIT = 2000, 500
RANK = {"critical": 4, "high": 3, "medium": 2, "low": 1, "info": 0}
URGENT = ("critical", "high")

#: The work order a fault `f` is on: its newest one not cancelled. Lateral, as `w`.
WORK_ORDER_SQL = """LEFT JOIN LATERAL (
  SELECT wo.id, wo.status, wo.crew_id, wo.etr, wo.updated_at FROM app.work_order_flag x
  JOIN app.work_order wo ON wo.id = x.work_order_id
  WHERE x.flag_id = f.id AND wo.status <> 'cancelled' ORDER BY wo.created_at DESC LIMIT 1) w ON true"""

#: Conditions over `f` and `w` for the queue's `crew` filter. `silent` takes %(silent)s, from [silent_orders].
CREW_FILTER = {
    "none": "f.status IN ('reported', 'assigned', 'in_progress') AND (w.crew_id IS NULL OR w.status = 'complete')",
    "silent": "f.status IN ('reported', 'assigned', 'in_progress') AND w.id = ANY(%(silent)s)",
}

#: For work orders with a crew: when the crew got it, its last update since then, and its phones on shift.
CREW_SQL = """
WITH o AS (
  SELECT wo.id, wo.crew_id, coalesce((SELECT max(r.created_at) FROM app.entity_revision r WHERE r.entity = 'work_order'
                                      AND r.entity_id = wo.id AND r.changes ? 'crew_id'), wo.created_at) AS assigned_at
  FROM app.work_order wo WHERE wo.crew_id IS NOT NULL
   AND CASE WHEN %(orders)s::text[] IS NULL THEN wo.status IN ('assigned', 'in_progress') ELSE wo.id = ANY(%(orders)s) END
), m AS (
  SELECT o.id, cm.user_id FROM o JOIN app.crew_member cm ON cm.crew_id = o.crew_id AND cm.left_at IS NULL
), u AS MATERIALIZED (   -- once per person, not per work order: row security makes each lookup dear
  SELECT user_id, (SELECT max(r.created_at) FROM app.report r WHERE r.user_id = d.user_id) AS at
  FROM (SELECT DISTINCT user_id FROM m) d
), said AS (
  SELECT m.id, u.at FROM m JOIN u USING (user_id)
  UNION ALL
  SELECT m.id, r.created_at FROM m JOIN app.work_order_flag x ON x.work_order_id = m.id
    JOIN app.hazard_flag_revision r ON r.flag_id = x.flag_id AND r.actor = m.user_id
  UNION ALL
  SELECT m.id, r.created_at FROM m
    JOIN app.entity_revision r ON r.entity = 'work_order' AND r.entity_id = m.id AND r.actor = m.user_id
  UNION ALL
  SELECT m.id, h.created_at FROM m JOIN app.work_order_flag x ON x.work_order_id = m.id
    JOIN app.photo h ON h.flag_id = x.flag_id AND h.uploaded_by = m.user_id
  UNION ALL
  SELECT m.id, e.created_at FROM m
    JOIN app.scouter_state_event e ON e.user_id = m.user_id AND e.work_order_id = m.id AND e.source = 'device'
), latest AS (SELECT id, max(at) AS at FROM said GROUP BY id),
phones AS (
  SELECT m.id, count(*) AS on_shift, max(s.heartbeat_at) AS heartbeat_at
  FROM m JOIN app.scouter_state s ON s.user_id = m.user_id AND s.state <> 'off_shift' GROUP BY m.id
)
SELECT o.id, o.assigned_at, CASE WHEN l.at >= o.assigned_at THEN l.at END AS crew_update_at,
       coalesce(p.on_shift, 0) AS on_shift, p.heartbeat_at
FROM o LEFT JOIN latest l ON l.id = o.id LEFT JOIN phones p ON p.id = o.id"""
NO_CREW = {"assigned_at": None, "crew_update_at": None, "on_shift": 0, "heartbeat_at": None}


async def crew_updates(conn, orders: Iterable[str | None] | None) -> dict[str, dict[str, Any]]:
    """CREW_SQL's rows by work order: for these, or with None for every one a crew is working."""
    ids = None if orders is None else sorted({o for o in orders if o})
    if ids == []:
        return {}
    rows = await (await conn.execute(CREW_SQL, {"orders": ids})).fetchall()
    return {r.pop("id"): r for r in map(dict, rows)}


async def silent_orders(conn, minutes: int) -> list[str]:
    limit = datetime.now(timezone.utc) - timedelta(minutes=minutes)
    return [oid for oid, r in (await crew_updates(conn, None)).items() if (r["crew_update_at"] or r["assigned_at"]) <= limit]


CIRCUITS_SQL = """
WITH RECURSIVE up(start, id, asset_type, parent_id, name, depth) AS (
  SELECT a.id, a.id, a.asset_type, a.parent_id, coalesce(a.name, a.external_id), 0 FROM app.asset a WHERE a.id = ANY(%(assets)s)
  UNION ALL
  SELECT up.start, a.id, a.asset_type, a.parent_id, coalesce(a.name, a.external_id), up.depth + 1
  FROM app.asset a JOIN up ON a.id = up.parent_id WHERE up.depth < 32 AND up.asset_type <> ALL(%(types)s)
)
SELECT start, id, name FROM up WHERE asset_type = ANY(%(types)s)"""


async def circuits(conn, assets: Iterable[str | None]) -> dict[str, dict[str, str]]:
    """The circuit or feeder each asset is on: itself or its nearest ancestor. Assets on none are left out."""
    ids = sorted({a for a in assets if a})
    if not ids:
        return {}
    rows = await (await conn.execute(CIRCUITS_SQL, {"assets": ids, "types": list(CIRCUIT_TYPES)})).fetchall()
    return {r["start"]: {"id": r["id"], "name": r["name"]} for r in rows}


@dataclass(frozen=True)
class Limits:
    unassigned_min: int = 30
    crew_update_min: int = 120
    cluster_faults: int = 4
    cluster_window_min: int = 60
    cluster_radius_mi: float = 0.5

    @classmethod
    def of(cls, settings: dict[str, Any]) -> Limits:
        return cls(**{k: settings[f"attention_{k}"] for k in cls.__dataclass_fields__})


def span(t: timedelta) -> str:
    """47 min, 2 h 5 min, 3 days."""
    m = max(0, int(t.total_seconds() // 60))
    if m < 60:
        return f"{m} min"
    if m < 48 * 60:
        return f"{m // 60} h" + (f" {m % 60} min" if m % 60 else "")
    return f"{m // 1440} days"


def _meters(a: dict, b: dict) -> float:
    la, lb = math.radians(a["lat"]), math.radians(b["lat"])
    h = (math.sin((lb - la) / 2) ** 2
         + math.cos(la) * math.cos(lb) * math.sin(math.radians(b["lon"] - a["lon"]) / 2) ** 2)
    return 2 * 6_371_008.8 * math.asin(math.sqrt(min(1.0, h)))


def _near(faults: list[dict], radius_m: float) -> list[list[dict]]:
    """Groups in which each fault is within the radius of another."""
    faults = sorted(faults, key=lambda f: f["lat"])
    parent = list(range(len(faults)))

    def root(i: int) -> int:
        while parent[i] != i:
            parent[i] = i = parent[parent[i]]
        return i

    reach = radius_m / 111_000   # degrees of latitude, a little wide
    for i, a in enumerate(faults):
        for j in range(i + 1, len(faults)):
            if faults[j]["lat"] - a["lat"] > reach:
                break
            if _meters(a, faults[j]) <= radius_m:
                parent[root(j)] = root(i)
    groups: dict[int, list[dict]] = defaultdict(list)
    for i, f in enumerate(faults):
        groups[root(i)].append(f)
    return list(groups.values())


def _item(rule: str, key: str, reason: str, since: datetime, faults: list[dict], *, order: dict | None = None,
          circuit: dict | None = None) -> dict[str, Any]:
    faults = sorted(faults, key=lambda f: (-RANK[f["severity"]], f["created_at"], f["id"]))
    return {"id": f"{rule}:{key}", "rule": rule, "severity": faults[0]["severity"], "reason": reason, "since": since,
            "faults": [{"id": f["id"], "hazard_type": f["hazard_type"], "severity": f["severity"], "status": f["status"],
                        "point": {"type": "Point", "coordinates": [f["lon"], f["lat"]]}} for f in faults],
            "work_order_id": order["work_order_id"] if order else None,
            "crew": {"id": order["crew_id"], "name": order["crew_name"]} if order and order["crew_id"] else None,
            "circuit": circuit}


def evaluate(faults: list[dict], limits: Limits, now: datetime) -> list[dict[str, Any]]:
    """The items for these open faults (rows of FAULTS_SQL with their `circuit` and CREW_SQL's columns), worst first."""
    items: list[dict[str, Any]] = []
    orders: dict[str, list[dict]] = defaultdict(list)
    for f in faults:
        if f["work_order_id"] and f["order_status"] != "complete":
            orders[f["work_order_id"]].append(f)
        done = f["order_status"] == "complete"
        if f["severity"] in URGENT and (f["crew_id"] is None or done):
            since = f["order_updated_at"] if done else f["created_at"]
            if now - since >= timedelta(minutes=limits.unassigned_min):
                why = (f"Still open {span(now - since)} after its work order was completed" if done
                       else f"No crew for {span(now - since)}")
                items.append(_item("unassigned", f["id"], f"{why}. The limit for critical and high faults is "
                                   f"{span(timedelta(minutes=limits.unassigned_min))}.", since, [f]))

    for oid, on in orders.items():
        o = on[0]
        if o["crew_id"]:
            since = o["crew_update_at"] or o["assigned_at"]
            if now - since >= timedelta(minutes=limits.crew_update_min):
                why = (f"No update from {o['crew_name']} for {span(now - since)}" if o["crew_update_at"]
                       else f"No update from {o['crew_name']} since it got the work order {span(now - since)} ago")
                beat = o["heartbeat_at"]
                phones = ("no phone of theirs is on shift" if not o["on_shift"] else
                          "their phones have never checked in" if beat is None else
                          "their phones are connected" if now - beat < timedelta(seconds=STALE_AFTER_S) else
                          f"their phones last checked in {span(now - beat)} ago")
                items.append(_item("crew_silent", oid, f"{why}; {phones}.", since, on, order=o))
        if o["etr"] and o["etr"] < now:
            n = len(on)
            items.append(_item("etr_overdue", oid, f"The restore time passed {span(now - o['etr'])} ago and "
                               f"{n} {'fault is' if n == 1 else 'faults are'} still open.", o["etr"], on, order=o))

    window = timedelta(minutes=limits.cluster_window_min)
    recent = [f for f in faults if now - f["created_at"] <= window]
    by_circuit: dict[str, list[dict]] = defaultdict(list)
    for f in recent:
        if f["circuit"]:
            by_circuit[f["circuit"]["id"]].append(f)
    groups = [(g[0]["circuit"], g) for g in by_circuit.values()]
    groups += [(None, g) for g in _near([f for f in recent if not f["circuit"]], limits.cluster_radius_mi * MI)]
    for circuit, group in groups:
        if len(group) < limits.cluster_faults or _together(group):
            continue
        first = min(group, key=lambda f: (f["created_at"], f["id"]))
        where = f"on {circuit['name']}" if circuit else f"within {limits.cluster_radius_mi:g} mi of each other"
        items.append(_item("fault_cluster", circuit["id"] if circuit else first["id"],
                           f"{len(group)} faults filed {where} in the last {limits.cluster_window_min} min. They may share a cause.",
                           first["created_at"], group, circuit=circuit))
    return sorted(items, key=lambda i: (-RANK[i["severity"]], i["since"], i["id"]))


def _together(group: list[dict]) -> bool:
    """Whether someone already handles these as one: all linked, or all on one work order."""
    return any(len(v) == 1 and None not in v for v in ({f["group_id"] for f in group}, {f["work_order_id"] for f in group}))


FAULTS_SQL = f"""
SELECT f.id, f.hazard_type, f.severity, f.status, ST_X(f.geom::geometry) AS lon, ST_Y(f.geom::geometry) AS lat,
       f.created_at, f.asset_id, f.group_id, w.id AS work_order_id, w.status AS order_status, w.crew_id, w.etr,
       w.updated_at AS order_updated_at, c.name AS crew_name
FROM app.hazard_flag f {WORK_ORDER_SQL}
LEFT JOIN app.crew c ON c.id = w.crew_id
WHERE f.status = ANY(%(open)s)
  AND (%(storm)s::text IS NULL OR f.storm_event_id = %(storm)s)
  AND (%(ter)s::text IS NULL OR EXISTS (SELECT 1 FROM app.territory t WHERE t.id = %(ter)s AND ST_Covers(t.geom, f.geom)))
ORDER BY f.created_at DESC LIMIT {FAULT_LIMIT + 1}"""


@router.get("/attention", operation_id="getAttention")
async def attention(request: Request, p: Principal = Depends(permit("triage.read")),
                    storm_event_id: Annotated[str | None, Query(pattern=r"^stm_[0-9a-f]{32}$")] = None,
                    territory_id: Annotated[str | None, Query(pattern=r"^ter_[0-9a-f]{32}$")] = None):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        limits = Limits.of(config.merge(await config.layers_for(conn, p.org_id)).settings)
        rows = await (await conn.execute(FAULTS_SQL, {"open": list(OPEN), "storm": storm_event_id,
                                                      "ter": territory_id})).fetchall()
        on = await circuits(conn, (r["asset_id"] for r in rows))
        crews = await crew_updates(conn, (r["work_order_id"] for r in rows))
    now = datetime.now(timezone.utc)
    faults = [{**r, **crews.get(r["work_order_id"], NO_CREW), "circuit": on.get(r["asset_id"])} for r in rows[:FAULT_LIMIT]]
    items = evaluate(faults, limits, now)
    return {"as_of": now.isoformat(), "count": len(items), "truncated": len(rows) > FAULT_LIMIT or len(items) > ITEM_LIMIT,
            "items": [{**i, "since": i["since"].isoformat()} for i in items[:ITEM_LIMIT]]}
