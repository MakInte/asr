"""The storm digest: what is open, what changed and what is due, for a shift change or a call.

`GET /digest` is made by rules from the records, on every request; no model is involved. Each line is a
sentence about a count, with the records it counts, so anything in it can be checked. A line whose count is
zero is left out, except the one that says nothing is open and the one that says nothing changed. Sections, in
order:

* `open`: open faults by severity, those with no crew, and fixed ones waiting for a sign-off;
* `attention`: the attention list (attention.py), one line for each rule that fired;
* `changes`: what happened in the last `hours`: faults filed, fixed, verified and closed without a repair,
  work orders completed, reports received;
* `crews`: how many crews are on open work, and the restore times due within `DUE`;
* `feeders`: the circuits with the most open faults, from two up;
* `reports`: reports their scouters have not confirmed yet;
* `alerts`: roadblock and flooding alerts in force.

A fault counts under a change if that is still its state: one filed and fixed in the window is in both; one
fixed and reopened is not in `changes.fixed`. "Open" is reported, assigned or in progress, as elsewhere.
"""

from __future__ import annotations

from collections import Counter, defaultdict
from datetime import datetime, timedelta, timezone
from typing import Annotated, Any, Iterable

from fastapi import APIRouter, Depends, Query, Request

from . import attention, config
from .access import permit
from .attention import RANK, span
from .db import Principal
from .faults import OPEN
from .kpis import STORM_REPORTS, load_storm, storm_params

router = APIRouter(tags=["triage"])

REFS, FEEDERS, ROW_LIMIT = 20, 5, 5000
DUE = timedelta(hours=4)
SEVERITIES = ("critical", "high", "medium", "low", "info")
UNCONFIRMED = ("machine_draft", "pending_review")

IN_TERRITORY = "(%(ter)s::text IS NULL OR EXISTS (SELECT 1 FROM app.territory t WHERE t.id = %(ter)s AND ST_Covers(t.geom, {}.geom)))"
#: Faults whose latest step, of those counted, was in the window; and the ones filed in it.
CHANGED_SQL = f"""
SELECT f.id, f.severity, f.status, f.created_at,
       (SELECT max(x.created_at) FROM app.hazard_flag_revision x WHERE x.flag_id = f.id AND x.to_status = 'remediated') AS fixed_at,
       (SELECT max(x.created_at) FROM app.hazard_flag_revision x WHERE x.flag_id = f.id AND x.to_status = f.status) AS status_at
FROM app.hazard_flag f
WHERE (f.status = 'remediated' OR f.updated_at >= %(since)s OR f.created_at >= %(since)s)
  AND (%(storm)s::text IS NULL OR f.storm_event_id = %(storm)s) AND {IN_TERRITORY.format('f')}
ORDER BY f.created_at DESC LIMIT {ROW_LIMIT}"""
DONE_SQL = f"""
SELECT wo.id, array_agg(f.id ORDER BY f.id) AS faults FROM app.work_order wo
JOIN app.work_order_flag x ON x.work_order_id = wo.id JOIN app.hazard_flag f ON f.id = x.flag_id
WHERE wo.status = 'complete' AND wo.updated_at >= %(since)s
  AND (%(storm)s::text IS NULL OR f.storm_event_id = %(storm)s) AND {IN_TERRITORY.format('f')}
GROUP BY wo.id ORDER BY wo.id LIMIT {ROW_LIMIT}"""
REPORTS_SQL = f"""
SELECT r.id, r.severity, r.urgent, r.review_state, r.created_at FROM app.report r
WHERE NOT r.placeholder AND (r.created_at >= %(since)s OR r.review_state = ANY(%(unconfirmed)s))
  AND {{storm}} AND {IN_TERRITORY.format('r')}
ORDER BY r.created_at DESC LIMIT {ROW_LIMIT}"""
ALERTS_SQL = f"""
SELECT a.id, a.alert_type, a.created_at FROM app.crew_alert a
WHERE a.cleared_at IS NULL AND a.expires_at > now()
  AND (%(storm)s::text IS NULL OR a.storm_event_id IS NULL OR a.storm_event_id = %(storm)s) AND {IN_TERRITORY.format('a')}
ORDER BY a.created_at DESC LIMIT {ROW_LIMIT}"""


def many(n: int, one: str, more: str | None = None) -> str:
    """1 fault, 2 faults."""
    return f"{n} {one if n == 1 else more or one + 's'}"


def worst(faults: Iterable[dict]) -> list[dict]:
    return sorted(faults, key=lambda f: (-RANK[f["severity"]], f["created_at"], f["id"]))


def urgent_of(urgent: int, total: int) -> str:
    return "" if not urgent else ", marked urgent" if total == 1 else f", {urgent} of them urgent"


def by_severity(faults: Iterable[dict]) -> str:
    """2 critical, 5 high."""
    n = Counter(f["severity"] for f in faults)
    return ", ".join(f"{n[s]} {s}" for s in SEVERITIES if n[s])


def line(section: str, key: str, text: str, count: int, kind: str, ids: Iterable[str]) -> dict[str, Any]:
    ids = list(dict.fromkeys(ids))
    return {"key": f"{section}.{key}", "section": section, "text": text, "count": count,
            "refs": [{"kind": kind, "id": i} for i in ids[:REFS]], "more": max(0, len(ids) - REFS)}


def _attention(items: list[dict], limits: attention.Limits, now: datetime) -> list[dict]:
    by: dict[str, list[dict]] = defaultdict(list)
    for i in items:
        by[i["rule"]].append(i)
    out = []

    def add(rule: str, text) -> None:
        if got := by.get(rule):
            out.append(line("attention", rule, text(got, span(now - min(i["since"] for i in got))), len(got), "fault",
                            (f["id"] for i in got for f in i["faults"])))
    crews = lambda got: ", ".join(sorted({i["crew"]["name"] for i in got if i["crew"]})[:3])   # noqa: E731
    limit = lambda m: span(timedelta(minutes=m))   # noqa: E731
    add("unassigned", lambda g, t: f"{many(len(g), 'critical or high fault has', 'critical or high faults have')} waited over "
        f"{limit(limits.unassigned_min)} for a crew; the longest for {t}.")
    add("crew_silent", lambda g, t: f"{many(len(g), 'work order has', 'work orders have')} had no crew update for over "
        f"{limit(limits.crew_update_min)} ({crews(g)}); the longest for {t}.")
    add("etr_overdue", lambda g, t: f"{many(len(g), 'restore time has', 'restore times have')} passed with faults still open "
        f"({crews(g) or 'no crew'}); the oldest {t} ago.")
    add("fault_cluster", lambda g, _: f"{many(len(g), 'group')} of new faults may share a cause: "
        + ", ".join(f"{len(i['faults'])} {'on ' + i['circuit']['name'] if i['circuit'] else 'close together'}" for i in g[:3]) + ".")
    return out


def build(open_faults: list[dict], items: list[dict], changed: list[dict], done: list[dict], reports: list[dict],
          alerts: list[dict], limits: attention.Limits, now: datetime, since: datetime) -> list[dict[str, Any]]:
    """The lines, from plain rows: `open_faults` as attention.evaluate takes them, `items` its answer."""
    out: list[dict[str, Any]] = []
    ids = lambda rows: [r["id"] for r in rows]   # noqa: E731
    window = span(now - since)

    faults = worst(open_faults)
    out.append(line("open", "total", f"{many(len(faults), 'fault is', 'faults are')} open: {by_severity(faults)}."
                    if faults else "No fault is open.", len(faults), "fault", ids(faults)))
    if free := [f for f in faults if f["crew_id"] is None or f["order_status"] == "complete"]:
        out.append(line("open", "no_crew", f"{many(len(free), 'open fault has', 'open faults have')} no crew: {by_severity(free)}.",
                        len(free), "fault", ids(free)))
    if fixed := worst(f for f in changed if f["status"] == "remediated"):
        out.append(line("open", "to_verify", f"{many(len(fixed), 'fixed fault waits', 'fixed faults wait')} for a sign-off.",
                        len(fixed), "fault", ids(fixed)))

    out += _attention(items, limits, now)

    def change(key: str, rows: list[dict], text: str, kind: str = "fault") -> None:
        if rows:
            out.append(line("changes", key, f"{text} in the last {window}.", len(rows), kind, ids(rows)))
    was = lambda n: "was" if n == 1 else "were"   # noqa: E731
    before = len(out)
    filed = worst(f for f in changed if f["created_at"] >= since)
    change("filed", filed, f"{many(len(filed), 'fault')} {was(len(filed))} filed ({by_severity(filed)})")
    rows = worst(f for f in changed if f["status"] in ("remediated", "verified") and f["fixed_at"] and f["fixed_at"] >= since)
    change("fixed", rows, f"{many(len(rows), 'fault')} {was(len(rows))} fixed")
    late = [f for f in changed if f["status_at"] and f["status_at"] >= since]
    rows = worst(f for f in late if f["status"] == "verified")
    change("verified", rows, f"{many(len(rows), 'repair')} {was(len(rows))} verified")
    rows = worst(f for f in late if f["status"] in ("cancelled", "duplicate"))
    change("closed", rows, f"{many(len(rows), 'fault')} {was(len(rows))} closed as a duplicate or without a repair")
    if done:
        out.append(line("changes", "orders_done", f"{many(len(done), 'work order')} {was(len(done))} completed in the last {window}.",
                        len(done), "fault", (f for d in done for f in d["faults"])))
    new = [r for r in reports if r["created_at"] >= since]
    urgent = sum(1 for r in new if r["urgent"])
    change("reports", sorted(new, key=lambda r: not r["urgent"]),
           f"{many(len(new), 'report')} {was(len(new))} received" + (f"{urgent_of(urgent, len(new))}," if urgent else ""), "report")
    if len(out) == before:
        out.append(line("changes", "none", f"Nothing was filed, fixed, verified or reported in the last {window}.", 0, "fault", ()))

    orders = {f["work_order_id"]: f for f in faults if f["crew_id"] and f["order_status"] != "complete"}
    if orders:
        crews = {f["crew_id"] for f in orders.values()}
        out.append(line("crews", "working", f"{many(len(crews), 'crew is', 'crews are')} on {many(len(orders), 'open work order')}.",
                        len(crews), "fault", (f["id"] for f in faults if f["work_order_id"] in orders)))
    due = sorted((f for f in orders.values() if f["etr"] and now <= f["etr"] <= now + DUE), key=lambda f: (f["etr"], f["work_order_id"]))
    if due:
        first = due[0]
        out.append(line("crews", "etr_due", f"{many(len(due), 'restore time falls', 'restore times fall')} due in the next {span(DUE)}; "
                        f"the first in {span(first['etr'] - now)} ({first['crew_name']}).", len(due), "fault",
                        (f["id"] for d in due for f in faults if f["work_order_id"] == d["work_order_id"])))

    on: dict[str, list[dict]] = defaultdict(list)
    for f in faults:
        if f["circuit"]:
            on[f["circuit"]["id"]].append(f)
    top = sorted((g for g in on.values() if len(g) > 1), key=lambda g: (-len(g), -RANK[g[0]["severity"]], g[0]["circuit"]["name"]))
    for g in top[:FEEDERS]:
        out.append(line("feeders", g[0]["circuit"]["id"], f"{g[0]['circuit']['name']} has {len(g)} open faults: {by_severity(g)}.",
                        len(g), "fault", ids(g)))

    if wait := sorted((r for r in reports if r["review_state"] in UNCONFIRMED), key=lambda r: (not r["urgent"], r["created_at"])):
        n = sum(1 for r in wait if r["urgent"])
        out.append(line("reports", "unconfirmed", f"{many(len(wait), 'report is', 'reports are')} not confirmed by the scouter yet"
                        + urgent_of(n, len(wait)) + f"; the oldest came in {span(now - min(r['created_at'] for r in wait))} ago.",
                        len(wait), "report", ids(wait)))
    kinds = Counter(a["alert_type"] for a in alerts)
    for kind, one in (("roadblock", "roadblock"), ("flooding", "flooding alert")):
        if n := kinds[kind]:
            out.append(line("alerts", kind, f"{many(n, one + ' is', one + 's are')} in force.", n, "crew_alert",
                            (a["id"] for a in alerts if a["alert_type"] == kind)))
    return out


async def gather(conn, org_id, storm_id: str | None, territory_id: str | None, hours: int) -> dict[str, Any]:
    """The digest as [conn]'s principal sees it: rows by row security, so a territory's supervisor gets theirs."""
    storm = await load_storm(conn, storm_id) if storm_id else None
    limits = attention.Limits.of(config.merge(await config.layers_for(conn, org_id)).settings)
    now = datetime.now(timezone.utc)
    since = now - timedelta(hours=hours)
    args = {"storm": storm_id, "ter": territory_id, "since": since, "unconfirmed": list(UNCONFIRMED), "open": list(OPEN),
            **(storm_params(storm) if storm else {})}

    async def rows(sql: str) -> list[dict[str, Any]]:
        return await (await conn.execute(sql, args)).fetchall()
    faults = await rows(attention.FAULTS_SQL)
    on = await attention.circuits(conn, (r["asset_id"] for r in faults))
    crews = await attention.crew_updates(conn, (r["work_order_id"] for r in faults))
    cut = len(faults) > attention.FAULT_LIMIT
    faults = [{**r, **crews.get(r["work_order_id"], attention.NO_CREW), "circuit": on.get(r["asset_id"])}
              for r in faults[:attention.FAULT_LIMIT]]
    more = [await rows(q) for q in (CHANGED_SQL, DONE_SQL, REPORTS_SQL.format(storm=STORM_REPORTS if storm else "true"), ALERTS_SQL)]
    return {"as_of": now, "since": since, "storm_event_id": storm_id, "territory_id": territory_id, "hours": hours,
            "truncated": cut or any(len(m) >= ROW_LIMIT for m in more),
            "lines": build(faults, attention.evaluate(faults, limits, now), *more, limits, now, since)}


@router.get("/digest", operation_id="getDigest")
async def digest(request: Request, p: Principal = Depends(permit("triage.read")),
                 storm_event_id: Annotated[str | None, Query(pattern=r"^stm_[0-9a-f]{32}$")] = None,
                 territory_id: Annotated[str | None, Query(pattern=r"^ter_[0-9a-f]{32}$")] = None,
                 hours: Annotated[int, Query(ge=1, le=72)] = 12):
    """What is open, what changed in the last `hours` and what is due, each line with the records it counts."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        d = await gather(conn, p.org_id, storm_event_id, territory_id, hours)
    return {**d, "as_of": d["as_of"].isoformat(), "since": d["since"].isoformat()}
