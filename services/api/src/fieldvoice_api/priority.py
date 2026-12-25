"""Fault prioritization (plan 4.5, SRV-TRI-3, T6.34, X8): a 0–100 score with its reasons.

The score adds up, from what the org has uploaded:

* severity of the fault (critical 40, high 28, medium 16, low 6, info 0), and 15 more for a safety hazard;
* customers affected: the customer count of the fault's asset or its nearest ancestor that has one
  (a circuit or transformer, from the uploaded counts), up to 25 on a log scale reaching 25 at 5 000;
* critical loads fed from the same circuit (the circuit's subtree), 5 each, up to 15;
* place in the hierarchy: a substation 10, a circuit 8, a transformer 5, anything else on the network 3;
* estimated repair time from the hazard type's `repair_hours`: 5 when it is 2 hours or less, 2.5 when
  it is 6 or less, so quick restorations come first among equals.

Every part says what it used (`reasons`), and every input that wasn't there is named in `missing`
(`customer_counts`, `asset`, `repair_hours`); a missing input scores 0, never a guess. The score is
computed with the caller's view of the data: restricted critical loads count only for those who may see
them (dispatchers are supervisors, who do).
"""

from __future__ import annotations

import math
from dataclasses import dataclass, field

SEVERITY = {"critical": 40.0, "high": 28.0, "medium": 16.0, "low": 6.0, "info": 0.0}
SAFETY = 15.0
CUSTOMERS_MAX, CUSTOMERS_FULL = 25.0, 5000
LOAD_EACH, LOADS_MAX = 5.0, 15.0
LEVEL = {"substation": 10.0, "circuit": 8.0, "feeder": 8.0, "transformer": 5.0}
LEVEL_OTHER = 3.0
CIRCUIT_TYPES = ("circuit", "feeder")


@dataclass(frozen=True)
class Inputs:
    severity: str
    safety: bool
    asset_type: str | None = None            # None: the fault has no asset
    customers: int | None = None             # None: no uploaded count on the asset or its ancestors
    customers_from: str | None = None        # the asset the count belongs to
    critical_loads: dict[str, int] = field(default_factory=dict)   # category -> count, on the circuit
    circuit: str | None = None
    repair_hours: float | None = None


@dataclass(frozen=True)
class Priority:
    score: float
    reasons: list[dict]
    missing: list[str]

    def as_dict(self) -> dict:
        return {"score": self.score, "reasons": self.reasons, "missing": self.missing}


def score(i: Inputs) -> Priority:
    reasons: list[dict] = []
    missing: list[str] = []

    def add(factor: str, points: float, detail: str) -> None:
        reasons.append({"factor": factor, "points": round(points, 1), "detail": detail})

    add("severity", SEVERITY.get(i.severity, 0.0), f"severity {i.severity}")
    if i.safety:
        add("safety", SAFETY, "a safety hazard")
    if i.customers is None:
        missing.append("customer_counts")
    else:
        pts = CUSTOMERS_MAX * min(1.0, math.log10(1 + i.customers) / math.log10(1 + CUSTOMERS_FULL))
        add("customers", pts, f"{i.customers} customers on {i.customers_from}")
    if i.asset_type is None:
        missing.append("asset")
    else:
        add("hierarchy", LEVEL.get(i.asset_type, LEVEL_OTHER), f"on a {i.asset_type}")
        if i.critical_loads:
            n = sum(i.critical_loads.values())
            kinds = ", ".join(f"{c} {k}" for k, c in sorted(i.critical_loads.items()))
            add("critical_loads", min(LOADS_MAX, LOAD_EACH * n), f"{n} critical loads on {i.circuit}: {kinds}")
    if i.repair_hours is None:
        missing.append("repair_hours")
    else:
        pts = 5.0 if i.repair_hours <= 2 else 2.5 if i.repair_hours <= 6 else 0.0
        add("repair_time", pts, f"about {i.repair_hours:g} h to repair")
    return Priority(round(min(100.0, sum(r["points"] for r in reasons)), 1), reasons, missing)


ANCESTORS_SQL = """
WITH RECURSIVE up(id, asset_type, parent_id, depth) AS (
  SELECT a.id, a.asset_type, a.parent_id, 0 FROM app.asset a WHERE a.id = %(asset)s
  UNION ALL
  SELECT a.id, a.asset_type, a.parent_id, up.depth + 1 FROM app.asset a JOIN up ON a.id = up.parent_id
  WHERE up.depth < 32
)
SELECT up.id, up.asset_type, up.depth, c.customers FROM up
LEFT JOIN app.customer_count c ON c.asset_id = up.id ORDER BY up.depth"""


async def gather(conn, flag: dict) -> Inputs:
    """The inputs for one fault row (`hazard_type`, `severity`, `asset_id`)."""
    ht = await (await conn.execute("SELECT attrs FROM app.code_list_item WHERE list = 'hazard_type' AND code = %s",
                                   (flag["hazard_type"],))).fetchone()
    attrs = ht["attrs"] if ht else {}
    repair = float(attrs["repair_hours"]) if attrs.get("repair_hours") else None
    safety = attrs.get("safety") == "yes" or flag["hazard_type"] in _DEFAULT_SAFETY
    if not flag.get("asset_id"):
        return Inputs(flag["severity"], safety, repair_hours=repair)
    chain = await (await conn.execute(ANCESTORS_SQL, {"asset": flag["asset_id"]})).fetchall()
    if not chain:
        return Inputs(flag["severity"], safety, repair_hours=repair)
    counted = next((r for r in chain if r["customers"] is not None), None)
    circuit = next((r["id"] for r in chain if r["asset_type"] in CIRCUIT_TYPES), None)
    loads: dict[str, int] = {}
    if circuit:
        rows = await (await conn.execute(
            """SELECT l.category, count(*) AS n FROM app.critical_load l
               WHERE l.asset_id IN (SELECT id FROM app.asset_subtree(%s)) GROUP BY l.category""", (circuit,))).fetchall()
        loads = {r["category"]: r["n"] for r in rows}
    return Inputs(flag["severity"], safety, chain[0]["asset_type"],
                  counted["customers"] if counted else None, counted["id"] if counted else None, loads, circuit, repair)


def _default_safety() -> frozenset[str]:
    from .pipeline.extract import DEFAULT_HAZARDS

    return frozenset(h.code for h in DEFAULT_HAZARDS if h.safety)


_DEFAULT_SAFETY = _default_safety()
