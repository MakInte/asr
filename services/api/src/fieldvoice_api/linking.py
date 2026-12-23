"""The link suggestion job `fv:link` (Rscribe plan T7.22): which earlier faults a new one may be the same
hazard as (`duplicate`) or worth seeing with (`related`). It only suggests; a person confirms or rejects
each suggestion (links.py, T7.21). Every suggestion is also a feed item.

It runs on the `geo` queue for each fault filed (`faults.file_flag`), again when the urgent fast path's fault
is classified or moved (`fastpath.classify`), and when a report's fields are extracted again (`fv:reextract`).
T7.20's `links.suggest_duplicate` still runs at once in the filer's transaction for the nearest same-type
fault; this job looks wider and scores what it finds. A pair is suggested once, of one kind: a pair with any
link already (suggested, confirmed or rejected) is left alone.

Stages, as the plan has them:

1. **Spatial.** Faults of the same org (RLS) within `RELATED_M` and `RELATED_H` of the new one: open ones, and
   remediated or verified ones changed within `RELATED_H` (a recurrence is related, not a duplicate).
   Cancelled faults and ones already marked `duplicate` are never candidates, nor members of the new
   fault's own group. `ST_DWithin` on `geography` gives metres and uses the GiST index, as projected
   geometry would. At most `CANDIDATES`, nearest first.
2. **Score** each candidate (`score_pair`) from what the two faults' reports say (`asset_id`, `circuit`,
   `related_mentions` once T7.27 extracts them) and from the faults (hazard type, distance, time apart).
   A `duplicate` needs both open, within `DUPLICATE_M` and `DUPLICATE_H`, and the same hazard type (or one
   still unclassified); two different asset ids, both stated, count strongly against it. A `related` link
   needs something shared beyond being near: the same circuit, the same asset, or a mention of the other's
   asset or circuit. Being near with the same hazard type is not enough (the eval's unrelated pairs).
   Embedding similarity of the two reports' titles and summaries (T7.25, `embed.similarity`) adds at most
   `SIM_WEIGHT` and a reason, never decides on its own: on the eval reports (`evals/embed`) a near pair of
   unrelated reports scored as high as a duplicate (0.69-0.77 against 0.69-0.78), since every report talks
   about poles and wires. It only lifts a pair that is above the background (`SIM_FLOOR`, the 90th
   percentile of all pairs of eval reports).
3. **Split** the new fault and its candidates into communities by modularity (`communities`: Louvain's
   local moving phase on the pair scores), so that in a storm a fault between two clusters is suggested
   only into the one it belongs with (Budde 2014 found modularity clustering beat ST-DBSCAN on civic
   reports). Only candidates in the new fault's community are suggested.
4. A score at or above `DUPLICATE_MIN` (duplicate) or `RELATED_MIN` (related) becomes a suggested link with
   its reasons, best first, at most `MAX_SUGGESTIONS` a run.

Tuning: the eval pairs in `evals/extract/pairs.jsonl` (T7.2: 4 duplicate, 3 related and 3 unrelated pairs)
carry text, not places, so `tests/test_linking.py` scores each pair as if 40 m and 2 hours apart, with both
the fields the eval expects and the fields the rules extract, and checks each pair comes out as labelled.
The starting distances are the plan's (100 m, 72 h; related wider). All synthetic: tune again on real pairs.
"""

from __future__ import annotations

import math
from dataclasses import dataclass, field
from datetime import datetime
from typing import Any
from uuid import UUID

from . import jobqueue
from .pipeline.numbers import normalize_id

DUPLICATE_M, DUPLICATE_H = 100.0, 72.0     # the plan's starting point; the published 60 m / 20 days is 311 data
RELATED_M, RELATED_H = 500.0, 168.0        # related: wider, a week
DUPLICATE_MIN, RELATED_MIN = 0.6, 0.5
SIM_FLOOR, SIM_FULL, SIM_WEIGHT = 0.6, 0.9, 0.1   # cosine: no lift at or below FLOOR, all of WEIGHT at FULL
SIM_REASON = 0.75                                 # "similar descriptions" from here
CANDIDATES, MAX_SUGGESTIONS = 25, 5
UNCLASSIFIED = "unclassified_hazard"
OPEN = ("reported", "assigned", "in_progress")


@dataclass(frozen=True)
class Fault:
    """What scoring knows about one fault: from the fault, and from its report's fields when it has one."""

    id: str
    hazard_type: str
    status: str
    lon: float
    lat: float
    created_at: datetime
    asset_id: str | None = None
    circuit: str | None = None
    mentions: frozenset[str] = field(default_factory=frozenset)   # normalised ids it names (T7.27)

    @staticmethod
    def of(row: dict[str, Any]) -> Fault:
        fields = row.get("fields") or {}
        mentions = fields.get("related_mentions") or []
        return Fault(row["id"], row["hazard_type"], row["status"], float(row["lon"]), float(row["lat"]),
                     row["created_at"], _norm(fields.get("asset_id")), _norm(fields.get("circuit")),
                     frozenset(m for m in (_norm(x) for x in mentions if isinstance(x, str)) if m))


@dataclass(frozen=True)
class Score:
    kind: str           # duplicate | related
    score: float
    reasons: list[str]


def _norm(v: Any) -> str | None:
    if not isinstance(v, str) or not v.strip():
        return None
    return normalize_id(v) or None


def metres(a: Fault, b: Fault) -> float:
    """Great-circle distance; close enough at these ranges (well under a metre in 500 m)."""
    p1, p2 = math.radians(a.lat), math.radians(b.lat)
    dp, dl = p2 - p1, math.radians(b.lon - a.lon)
    h = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * 6_371_008.8 * math.asin(math.sqrt(h))


def _words(s: str) -> str:
    return s.replace("_", " ")


def _apart(hours: float) -> str:
    minutes = int(hours * 60)
    if minutes < 1:
        return "filed within a minute of each other"
    if minutes < 120:
        return f"filed {minutes} min apart"
    return f"filed {round(hours)} h apart" if hours < 48 else f"filed {round(hours / 24)} days apart"


def score_pair(new: Fault, old: Fault, distance_m: float | None = None, hours: float | None = None,
               similarity: float | None = None) -> Score | None:
    """The better of a duplicate and a related suggestion for the pair, or None when it is neither.
    [distance_m] and [hours] default to what the two faults say; [similarity] is the cosine similarity of
    their reports' vectors, when both have one."""
    d = metres(new, old) if distance_m is None else distance_m
    h = abs((new.created_at - old.created_at).total_seconds()) / 3600 if hours is None else hours
    same_type = new.hazard_type == old.hazard_type and new.hazard_type != UNCLASSIFIED
    unknown_type = UNCLASSIFIED in (new.hazard_type, old.hazard_type)
    same_asset = new.asset_id is not None and new.asset_id == old.asset_id
    other_asset = new.asset_id is not None and old.asset_id is not None and not same_asset
    same_circuit = new.circuit is not None and new.circuit == old.circuit
    other_circuit = new.circuit is not None and old.circuit is not None and not same_circuit
    named = ({old.asset_id, old.circuit} - {None}) & new.mentions or ({new.asset_id, new.circuit} - {None}) & old.mentions
    ft = round(d / 0.3048)
    lift = 0.0 if similarity is None else SIM_WEIGHT * min(1.0, max(0.0, (similarity - SIM_FLOOR) /
                                                                      (SIM_FULL - SIM_FLOOR)))
    alike = "similar descriptions" if similarity is not None and similarity >= SIM_REASON else ""

    def reasons(*extra: str) -> list[str]:
        out = [f"{ft} ft apart"]
        if same_type:
            out.append(f"same hazard type: {_words(new.hazard_type)}")
        elif unknown_type:
            out.append("hazard type not yet known")
        out += [e for e in extra if e]
        out.append(_apart(h))
        return out

    shared = ("same asset: " + new.asset_id if same_asset else "",
              "same circuit: " + new.circuit if same_circuit else "",
              "mentions " + ", ".join(sorted(named)) if named else "", alike)

    if (new.status in OPEN and old.status in OPEN and d <= DUPLICATE_M and h <= DUPLICATE_H
            and (same_type or unknown_type)):
        s = 0.35 * (1 - d / DUPLICATE_M) + 0.15 * (1 - h / DUPLICATE_H) + (0.3 if same_type else 0.15)
        s += 0.3 if same_asset else -0.3 if other_asset else 0.0
        s += 0.1 if same_circuit else -0.2 if other_circuit else 0.0
        s += 0.1 if named else 0.0
        s += lift
        s = round(min(1.0, max(0.0, s)), 2)
        if s >= DUPLICATE_MIN:
            return Score("duplicate", s, reasons(*shared))

    if d <= RELATED_M and h <= RELATED_H and (same_asset or same_circuit or named):
        s = 0.2 + 0.25 * sum(map(bool, (same_asset, same_circuit, named)))
        s += 0.2 * (1 - d / RELATED_M) + 0.1 * (1 - h / RELATED_H) + (0.15 if same_type else 0.0) + lift
        s = round(min(1.0, s), 2)
        if s >= RELATED_MIN:
            return Score("related", s, reasons(*shared))
    return None


def communities(nodes: list[str], weights: dict[tuple[str, str], float]) -> dict[str, int]:
    """Louvain's local moving phase: each node joins the neighbouring community that most raises modularity,
    until none moves. [weights] are undirected edges (either order). Deterministic: nodes in the given order.
    Small graphs only (a fault and its candidates), so one level is enough."""
    adj: dict[str, dict[str, float]] = {n: {} for n in nodes}
    for (u, v), w in weights.items():
        if u != v and w > 0 and u in adj and v in adj:
            adj[u][v] = adj[v][u] = max(w, adj[u].get(v, 0.0))
    k = {n: sum(adj[n].values()) for n in nodes}
    m2 = sum(k.values())
    comm = {n: i for i, n in enumerate(nodes)}
    if m2 == 0:
        return comm
    tot = {comm[n]: k[n] for n in nodes}
    for _ in range(50):
        moved = False
        for n in nodes:
            here = comm[n]
            tot[here] -= k[n]
            links: dict[int, float] = {}
            for v, w in adj[n].items():
                links[comm[v]] = links.get(comm[v], 0.0) + w
            best, gain = here, links.get(here, 0.0) - tot[here] * k[n] / m2
            for c in sorted(links):
                g = links[c] - tot[c] * k[n] / m2
                if g > gain + 1e-12:
                    best, gain = c, g
            comm[n] = best
            tot[best] = tot.get(best, 0.0) + k[n]
            moved |= best != here
        if not moved:
            break
    return comm


CANDIDATE_SQL = """
SELECT f.id, f.hazard_type, f.status, f.created_at, ST_X(f.geom::geometry) AS lon, ST_Y(f.geom::geometry) AS lat,
       f.report_id, r.body->'fields' AS fields
FROM app.hazard_flag m
JOIN app.hazard_flag f ON f.id <> m.id
LEFT JOIN app.report r ON r.id = f.report_id
WHERE m.id = %(id)s
  AND f.status NOT IN ('cancelled', 'duplicate')
  AND (f.status = ANY(%(open)s) OR f.updated_at > now() - make_interval(hours => %(h)s::int))
  AND ST_DWithin(f.geom, m.geom, %(m)s)
  AND abs(extract(epoch FROM f.created_at - m.created_at)) <= %(h)s * 3600
  AND (m.group_id IS NULL OR f.group_id IS DISTINCT FROM m.group_id)
ORDER BY ST_Distance(f.geom, m.geom), f.id
LIMIT %(n)s
"""

ME_SQL = """
SELECT f.id, f.hazard_type, f.status, f.created_at, ST_X(f.geom::geometry) AS lon, ST_Y(f.geom::geometry) AS lat,
       f.report_id, r.body->'fields' AS fields
FROM app.hazard_flag f LEFT JOIN app.report r ON r.id = f.report_id WHERE f.id = %s
"""


async def suggest_links(conn, org_id: Any, flag_id: str) -> list[str]:
    """Stages 1-4 for fault [flag_id]; the ids of the links it suggested."""
    from .links import pair, suggest

    me_row = await (await conn.execute(ME_SQL, (flag_id,))).fetchone()
    if me_row is None or me_row["status"] in ("cancelled", "duplicate"):
        return []
    me = Fault.of(me_row)
    rows = await (await conn.execute(CANDIDATE_SQL, {"id": flag_id, "open": list(OPEN), "h": RELATED_H,
                                                     "m": RELATED_M, "n": CANDIDATES})).fetchall()
    if not rows:
        return []
    cands = [Fault.of(r) for r in rows]
    report_of = {r["id"]: r["report_id"] for r in [me_row, *rows] if r["report_id"]}
    sims: dict[str, float] = {}
    if me_row["report_id"]:
        from .embed import similarity

        by_report = await similarity(conn, "report", me_row["report_id"], list(set(report_of.values())))
        sims = {fid: by_report[rid] for fid, rid in report_of.items() if rid in by_report}
    known = {(r["a"], r["b"]) for r in await (await conn.execute(
        "SELECT a, b FROM app.fault_link WHERE a = %s OR b = %s", (flag_id, flag_id))).fetchall()}

    scores: dict[str, Score] = {}
    for c in cands:
        s = score_pair(me, c, similarity=sims.get(c.id))
        # A fault a person filed by hand passed (or overrode) the duplicate check already: related only.
        if s is not None and s.kind == "duplicate" and me_row["report_id"] is None:
            s = None
        if s is not None and pair(me.id, c.id) not in known:
            scores[c.id] = s
    if not scores:
        return []

    # Stage 3: the new fault's community among the candidates.
    nodes = [me.id] + [c.id for c in cands]
    weights = {(me.id, cid): s.score for cid, s in scores.items()}
    for i, x in enumerate(cands):
        for y in cands[i + 1:]:
            s = score_pair(x, y)
            if s is not None:
                weights[(x.id, y.id)] = s.score
    comm = communities(nodes, weights)
    keep = sorted(((s, cid) for cid, s in scores.items() if comm[cid] == comm[me.id]),
                  key=lambda t: (-t[0].score, t[1]))

    made = []
    for s, cid in keep[:MAX_SUGGESTIONS]:
        lid = await suggest(conn, org_id, me.id, cid, s.kind, score=s.score, reasons=s.reasons)
        if lid is not None:
            made.append(lid)
    return made


async def enqueue(conn, org_id: Any, flag_id: str) -> None:
    """In the caller's transaction: look for links once it commits (`fv:link`, queue `geo`)."""
    await jobqueue.enqueue(conn, "fv:link", queue="geo", args={"org_id": str(org_id), "flag_id": flag_id},
                           key=f"link:{flag_id}")


@jobqueue.tasks.task(name="link", queue="geo")
async def link(org_id: str, flag_id: str) -> None:
    res = jobqueue.resources()
    async with res.db.tx(UUID(org_id)) as conn:
        await suggest_links(conn, org_id, flag_id)
