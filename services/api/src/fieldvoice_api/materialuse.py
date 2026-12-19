"""Material roll-up for one storm event (plan 4.8): what crews said they used, per storm, circuit and zone.

`GET /storm-events/{storm_id}/materials` adds up the `materials` the extractor found in each of the storm's
reports (kpis.STORM_REPORTS: its time window, withdrawn reports left out). A line is a catalogue code with
its unit, the quantity said, how many reports named it, and how many of those said no quantity, because a
missing quantity is not a zero. Reports are grouped by the circuit the worker named and by the storm's
patrol zone they fall in; those with neither go under `null`.
"""

from __future__ import annotations

from typing import Annotated, Any

from fastapi import APIRouter, Depends, Path, Request

from .access import permit
from .db import Principal
from .kpis import STM, STORM_REPORTS, load_storm, storm_params

router = APIRouter(tags=["triage"])


def rollup(rows: list[dict], catalogue: dict[str, dict]) -> dict[str, Any]:
    """rows: {circuit, zone_id, zone_name, materials: [{code, name, unit, quantity?}]}, one per report."""
    def lines(subset: list[dict]) -> list[dict]:
        acc: dict[str, dict] = {}
        for r in subset:
            for m in r["materials"]:
                code = m.get("code")
                if not code:
                    continue
                cat = catalogue.get(code, {})
                line = acc.setdefault(code, {"code": code, "name": cat.get("name") or m.get("name"),
                                             "unit": cat.get("unit") or m.get("unit"), "quantity": 0,
                                             "reports": 0, "unquantified": 0})
                line["reports"] += 1
                if isinstance(m.get("quantity"), (int, float)):
                    line["quantity"] += m["quantity"]
                else:
                    line["unquantified"] += 1
        return sorted(acc.values(), key=lambda x: x["code"])

    circuits = sorted({r["circuit"] for r in rows}, key=lambda c: (c is None, c or ""))
    zones = {r["zone_id"]: r["zone_name"] for r in rows}
    return {
        "reports": len(rows),
        "reports_with_materials": sum(1 for r in rows if r["materials"]),
        "totals": lines(rows),
        "by_circuit": [{"circuit": c, "materials": lines([r for r in rows if r["circuit"] == c])} for c in circuits],
        "by_zone": [{"zone_id": z, "zone_name": zones[z], "materials": lines([r for r in rows if r["zone_id"] == z])}
                    for z in sorted(zones, key=lambda z: (z is None, zones[z] or "", z or ""))],
    }


@router.get("/storm-events/{storm_id}/materials", operation_id="getMaterialRollup")
async def material_rollup(storm_id: Annotated[str, Path(pattern=STM)], request: Request,
                          p: Principal = Depends(permit("kpi.read"))) -> dict[str, Any]:
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        storm = await load_storm(conn, storm_id)
        rows, catalogue = await storm_material_rows(conn, storm)
    return {"storm_event_id": storm_id, "exercise": storm["exercise"], **rollup(rows, catalogue)}


async def storm_material_rows(conn, storm: dict) -> tuple[list[dict], dict[str, dict]]:
    """The storm's reports' materials and the catalogue (with unit costs), for rollup()."""
    rows = await (await conn.execute(
        f"""SELECT r.body #>> '{{fields,circuit}}' AS circuit,
                   coalesce(r.body #> '{{fields,materials}}', '[]'::jsonb) AS materials, z.id AS zone_id,
                   z.name AS zone_name
            FROM app.report r
            LEFT JOIN LATERAL (SELECT pz.id, pz.name FROM app.patrol_zone pz
                               WHERE pz.storm_event_id = %(storm)s AND r.geom IS NOT NULL
                                 AND ST_Covers(pz.geom, r.geom)
                               ORDER BY pz.created_at LIMIT 1) z ON true
            WHERE {STORM_REPORTS} AND r.review_state <> 'withdrawn'""",
        {**storm_params(storm), "storm": storm["id"]})).fetchall()
    catalogue = {r["code"]: dict(r) for r in await (await conn.execute(
        "SELECT code, name, unit, unit_cost FROM app.material_item")).fetchall()}
    return [{**r, "materials": r["materials"] if isinstance(r["materials"], list) else []} for r in rows], catalogue
