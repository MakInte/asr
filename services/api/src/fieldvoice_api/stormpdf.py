"""Storm summary PDF (plan 5.2, SRV-RPT-4): one storm event on paper, for managers, mutual-aid partners and
the after-action file.

`GET /storm-events/{storm_id}/summary.pdf` holds the headline numbers (storm_kpis_at), damage by type,
by circuit, by patrol zone and by day, known costs, a list of the faults and a set of photos. Duplicates
are left out of every count. An exercise storm (plan 6.8) carries a banner on every page.

Costs are known costs only: the materials crews said they used (materialuse) priced at the catalogue's
unit cost. A material without a unit cost, or a report that named a material without a quantity, is
listed as not priced rather than counted as zero. Nothing is estimated.

Photos are the storm's fault photos, worst severity first, up to `photos`; JPEGs and plain PNGs are
shown, other kinds and files that no longer open are listed as not shown. Times are in `tz` (an IANA
name, default UTC). The PDF is built here with no dependency (pdfdoc) and every download is audited.
"""

from __future__ import annotations

import hashlib
from collections import Counter
from datetime import datetime, timezone
from decimal import ROUND_HALF_UP, Decimal
from typing import Annotated, Any
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

import anyio
from fastapi import APIRouter, Depends, Path, Query, Request, Response

from . import audit, sealed
from .access import permit
from .db import Principal
from .kpis import SEVERITIES, STM, load_storm, storm_kpis_at
from .materialuse import rollup, storm_material_rows
from .pdfdoc import MARGIN, Document, Flow, Image, ImageError, wrap
from .problems import ApiError
from .summaries import CIRCUIT

router = APIRouter(tags=["exports"])

MAX_FAULTS_LISTED = 500
MAX_PHOTO_BYTES = 12 * 1024 * 1024
MAX_PHOTOS_BYTES = 64 * 1024 * 1024
RESOLVED = ("remediated", "verified")
OPEN = ("reported", "assigned", "in_progress")
RANK = {s: i for i, s in enumerate(SEVERITIES)}


# ---- the numbers (pure) ------------------------------------------------------------------------------------


def group(faults: list[dict], key: str) -> list[dict]:
    """Per value of `key`: total, open, resolved, cancelled and by severity; the empty value last."""
    out: dict[Any, dict] = {}
    for f in faults:
        g = out.setdefault(f[key], {"name": f[key], "total": 0, "open": 0, "resolved": 0, "cancelled": 0,
                                    "by_severity": dict.fromkeys(SEVERITIES, 0)})
        g["total"] += 1
        g["open"] += f["status"] in OPEN
        g["resolved"] += f["status"] in RESOLVED
        g["cancelled"] += f["status"] == "cancelled"
        g["by_severity"][f["severity"]] += 1
    return sorted(out.values(), key=lambda g: (g["name"] is None, -g["total"], str(g["name"])))


def by_day(faults: list[dict], resolutions: list[datetime], tz: ZoneInfo) -> list[dict]:
    filed = Counter(f["created_at"].astimezone(tz).date().isoformat() for f in faults)
    resolved = Counter(t.astimezone(tz).date().isoformat() for t in resolutions)
    return [{"day": d, "filed": filed[d], "resolved": resolved[d]} for d in sorted(set(filed) | set(resolved))]


def costs(totals: list[dict], catalogue: dict[str, dict]) -> dict:
    """Known costs of the material totals: quantity x unit cost, and what could not be priced."""
    lines, unpriced, known = [], [], Decimal("0")
    for t in totals:
        unit_cost = catalogue.get(t["code"], {}).get("unit_cost")
        line = {**t, "unit_cost": unit_cost, "cost": None}
        if unit_cost is not None and t["quantity"]:
            line["cost"] = (Decimal(str(t["quantity"])) * Decimal(unit_cost)).quantize(Decimal("0.01"),
                                                                                       ROUND_HALF_UP)
            known += line["cost"]
        if unit_cost is None:
            unpriced.append({**t, "why": "no unit cost in the catalogue"})
        elif t["unquantified"]:
            unpriced.append({**t, "why": f"{t['unquantified']} report(s) gave no quantity"})
        lines.append(line)
    return {"lines": lines, "known_total": known, "unpriced": unpriced}


# ---- the layout (pure) -------------------------------------------------------------------------------------


def _money(v: Decimal | None) -> str:
    return "" if v is None else f"${v:,.2f}"


def _qty(v: float) -> str:
    return f"{v:g}"


def _when(v: datetime | None, tz: ZoneInfo) -> str:
    return v.astimezone(tz).strftime("%Y-%m-%d %H:%M %Z") if v else "-"


def _title(s: str | None) -> str:
    return (s or "none").replace("_", " ")


def render(s: dict, images: dict[str, bytes | str]) -> bytes:
    """s: the summary (see gather()); images: photo id -> its bytes, or why it is not shown."""
    tz = ZoneInfo(s["tz"])
    storm, k = s["storm"], s["kpis"]
    made = s["made"]
    doc = Document(f"Storm summary: {storm['name']}", made)
    flow = Flow(doc, f"Birdseye storm summary · {storm['name']} · made {_when(made, tz)}",
                "EXERCISE · drill data, not real damage" if storm["exercise"] else "")
    flow.new_page()
    flow.para(f"Storm summary: {storm['name']}", 20, bold=True)
    flow.space(4)
    flow.pairs([
        ("Storm event", storm["id"]),
        ("Status", storm["status"] + (" (exercise)" if storm["exercise"] else "")),
        ("Started", _when(storm["started_at"], tz)),
        ("Ended", _when(storm["ended_at"], tz) if storm["ended_at"] else "not ended"),
        ("Made", f"{_when(made, tz)} by {s['made_by']}"),
        ("Times", f"in {s['tz']}"),
    ])

    flow.heading("At a glance")
    f, wo, rp, co = k["faults"], k["work_orders"], k["reports"], k["customers_out"]
    resolved = sum(f["by_status"].get(x, 0) for x in RESOLVED)
    rows = [("Faults", f"{s['counted']} counted ({f['by_status'].get('duplicate', 0)} duplicates left out); "
                       f"{f['open']} open, {resolved} resolved, {f['by_status'].get('cancelled', 0)} cancelled"),
            ("Open by severity", ", ".join(f"{n} {sev}" for sev, n in f["open_by_severity"].items())),
            ("Work orders", f"{wo['total']} ({', '.join(f'{n} {st}' for st, n in wo['by_status'].items() if n)})"
             if wo["total"] else "none"),
            ("Field reports", f"{rp['total']}, {rp['urgent']} urgent")]
    rows.append(("Customers out (est.)", "unknown" if co["value"] is None else
                 f"{co['value']:,} across {co['assets_counted']} asset(s) with an open fault"))
    flow.pairs(rows)
    gaps = "; ".join(f"{m['count']} {m['detail']}" for m in co["missing"])
    flow.para(co["label"] + (f" Not counted: {gaps}." if gaps else ""), 7.5, grey=0.35)

    flow.heading("Damage by type")
    flow.table(["Type", "Faults", "Open", "Resolved", "Critical", "High", "Medium", "Low", "Info"],
               [[_title(g["name"]), str(g["total"]), str(g["open"]), str(g["resolved"])]
                + [str(g["by_severity"][x]) for x in SEVERITIES] for g in s["by_type"]] or [["none"] + [""] * 8],
               [4, 1.2, 1, 1.4, 1.2, 1, 1.3, 1, 1], right=frozenset(range(1, 9)))

    flow.heading("Damage by location")
    flow.para("By circuit (the nearest circuit or feeder above the fault's asset)", 9, bold=True)
    flow.table(["Circuit", "Faults", "Open", "Resolved"],
               [[g["name"] or "no circuit (no asset linked)", str(g["total"]), str(g["open"]), str(g["resolved"])]
                for g in s["by_circuit"]] or [["none", "", "", ""]], [5, 1, 1, 1], right=frozenset({1, 2, 3}))
    flow.para("By patrol zone (a fault in overlapping zones is counted in the first drawn)", 9, bold=True)
    flow.table(["Patrol zone", "Faults", "Open", "Resolved"],
               [[g["name"] or "in no zone", str(g["total"]), str(g["open"]), str(g["resolved"])]
                for g in s["by_zone"]] or [["none", "", "", ""]], [5, 1, 1, 1], right=frozenset({1, 2, 3}))

    flow.heading("Damage by date")
    flow.table([f"Day ({s['tz']})", "Faults filed", "Faults resolved"],
               [[d["day"], str(d["filed"]), str(d["resolved"])] for d in s["by_day"]] or [["none", "", ""]],
               [3, 1, 1], right=frozenset({1, 2}))

    c = s["costs"]
    flow.heading("Known costs")
    flow.para("Materials crews reported using, priced at the catalogue's unit cost. Known costs only: labour, "
              "equipment and anything not reported or not priced are not included.", 8.5, grey=0.3)
    flow.table(["Code", "Material", "Quantity", "Unit", "Unit cost", "Cost"],
               [[x["code"], x["name"] or "", _qty(x["quantity"]), x["unit"] or "", _money(x["unit_cost"]),
                 _money(x["cost"])] for x in c["lines"]] or [["", "no materials reported", "", "", "", ""]],
               [1.4, 3.4, 1, 0.9, 1.1, 1.2], right=frozenset({2, 4, 5}))
    flow.pairs([("Known total", _money(c["known_total"]))])
    if c["unpriced"]:
        flow.para("Not priced:", 9, bold=True)
        for x in c["unpriced"]:
            flow.para(f"{x['code']} {x['name'] or ''}: {x['why']}", 8.5)

    flow.heading("Faults")
    listed = s["faults"]
    if s["counted"] > len(listed):
        flow.para(f"The {len(listed)} most severe of {s['counted']} faults.", 8.5, grey=0.3)
    flow.table(["Fault", "Type", "Severity", "Status", "Circuit", "Filed", "Lat, lon"],
               [[x["id"], _title(x["hazard_type"]), x["severity"], _title(x["status"]), x["circuit"] or "",
                 _when(x["created_at"], tz), "" if x["lat"] is None else f"{x['lat']:.5f}, {x['lon']:.5f}"]
                for x in listed] or [["none"] + [""] * 6],
               [2.6, 1.6, 1, 1.2, 1.4, 1.6, 1.7], size=7)

    flow.heading("Photos")
    photos = s["photos"]
    if not photos:
        flow.para("No photos of this storm's faults.", 9)
    elif s["photo_total"] > len(photos):
        flow.para(f"{len(photos)} of {s['photo_total']} photos, worst severity first.", 8.5, grey=0.3)
    shown, missing = [], []
    for ph in photos:
        img = images.get(ph["id"])
        caption = (f"{ph['kind']} · {_title(ph['hazard_type'])} · {ph['severity']} · {ph['flag_id']} · "
                   f"{_when(ph['taken_at'], tz)} · {ph['lat']:.5f}, {ph['lon']:.5f}")
        try:
            if not isinstance(img, bytes):
                raise ImageError(img or "unavailable")
            shown.append((Image.read(img, ph["content_type"]), caption))
        except ImageError as e:
            missing.append(f"Not shown ({e}): {caption}")
    cell_w, cell_h, gap = (flow.room - 14) / 2, 190.0, 34.0
    for i in range(0, len(shown), 2):           # two to a row
        flow.need(cell_h + gap)
        top = flow.y
        for col, (img, caption) in enumerate(shown[i:i + 2]):
            scale = min(cell_w / img.w, cell_h / img.h)
            w, h = img.w * scale, img.h * scale
            x = flow.left + col * (cell_w + 14)
            flow.page.image(img, x, top - 4 - h, w, h)
            for j, line in enumerate(wrap(caption, 7, cell_w)[:3]):
                flow.page.text(x, top - 4 - h - 10 - j * 9, line, 7, grey=0.25)
        flow.y = top - 4 - cell_h - gap
    for line in missing:
        flow.para(line, 8)
    if shown:
        flow.space(4)
        flow.para("Each photo shown matched the SHA-256 hash the phone signed when it was taken.", 7.5, grey=0.35)
    assert flow.y > MARGIN - 40
    return flow.finish()


# ---- the data ----------------------------------------------------------------------------------------------


async def gather(conn, storm: dict, moment: datetime, tz: str, made_by: str, photo_limit: int) -> dict:
    zone = ZoneInfo(tz)
    kpis = await storm_kpis_at(conn, storm, moment)
    faults = [dict(r) for r in await (await conn.execute(
        f"""SELECT f.id, f.hazard_type, f.severity, f.status, f.created_at, c.name AS circuit, z.name AS zone,
                   ST_X(f.geom::geometry) AS lon, ST_Y(f.geom::geometry) AS lat
            FROM app.hazard_flag f {CIRCUIT}
            LEFT JOIN LATERAL (SELECT pz.name FROM app.patrol_zone pz
                               WHERE pz.storm_event_id = f.storm_event_id AND ST_Covers(pz.geom, f.geom)
                               ORDER BY pz.created_at, pz.id LIMIT 1) z ON true
            WHERE f.storm_event_id = %s AND f.status <> 'duplicate' AND f.created_at <= %s
            ORDER BY f.created_at, f.id""", (storm["id"], moment))).fetchall()]
    resolutions = [r["created_at"] for r in await (await conn.execute(
        """SELECT r.created_at FROM app.hazard_flag_revision r JOIN app.hazard_flag f ON f.id = r.flag_id
           WHERE f.storm_event_id = %s AND f.status <> 'duplicate' AND r.to_status = 'remediated'
             AND r.created_at <= %s""", (storm["id"], moment))).fetchall()]
    material_rows, catalogue = await storm_material_rows(conn, storm)
    photos = [dict(r) for r in await (await conn.execute(
        """SELECT ph.id, ph.flag_id, ph.kind, ph.content_type, ph.object_key, ph.sha256, ph.size, ph.taken_at,
                  ph.content_deleted_at,
                  ST_X(ph.geom::geometry) AS lon, ST_Y(ph.geom::geometry) AS lat, f.hazard_type, f.severity,
                  count(*) OVER () AS total
           FROM app.photo ph JOIN app.hazard_flag f ON f.id = ph.flag_id
           WHERE f.storm_event_id = %s AND f.status <> 'duplicate' AND ph.layer = 'photo'
           ORDER BY array_position(%s::text[], f.severity::text), f.created_at, f.id,
                    array_position(ARRAY['before', 'during', 'after'], ph.kind::text), ph.taken_at, ph.id
           LIMIT %s""", (storm["id"], list(SEVERITIES), photo_limit))).fetchall()]
    listed = sorted(faults, key=lambda f: (RANK[f["severity"]], f["created_at"], f["id"]))[:MAX_FAULTS_LISTED]
    return {
        "storm": {k: storm[k] for k in ("id", "name", "status", "exercise", "started_at", "ended_at")},
        "made": moment, "made_by": made_by, "tz": tz, "kpis": kpis, "counted": len(faults),
        "by_type": group(faults, "hazard_type"), "by_circuit": group(faults, "circuit"),
        "by_zone": group(faults, "zone"), "by_day": by_day(faults, resolutions, zone),
        "costs": costs(rollup(material_rows, catalogue)["totals"], catalogue),
        "faults": listed, "photos": photos, "photo_total": photos[0]["total"] if photos else 0,
    }


async def load_images(request: Request, org_id: str, photos: list[dict]) -> dict[str, bytes | str]:
    settings, store = request.app.state.settings, request.app.state.store
    out: dict[str, bytes | str] = {}
    budget = MAX_PHOTOS_BYTES
    for ph in photos:
        if ph["content_type"] not in ("image/jpeg", "image/png"):
            out[ph["id"]] = f"{ph['content_type']} is not shown in PDFs"
            continue
        if ph["content_deleted_at"] is not None:
            out[ph["id"]] = "deleted under the retention rule"
            continue
        if ph["size"] > MAX_PHOTO_BYTES or ph["size"] > budget:
            out[ph["id"]] = "too large for the PDF"
            continue
        if not settings.content_key_secret:
            out[ph["id"]] = "photo storage is not configured"
            continue
        try:
            data = sealed.unseal(settings.content_key_secret, org_id, ph["object_key"],
                                 await store.get(ph["object_key"]))
        except (KeyError, FileNotFoundError):
            out[ph["id"]] = "the file is no longer stored"
            continue
        except sealed.SealError:
            out[ph["id"]] = "the stored file does not open"
            continue
        if hashlib.sha256(data).digest() != bytes(ph["sha256"]):
            out[ph["id"]] = "the stored file does not match its hash"
            continue
        budget -= len(data)
        out[ph["id"]] = data
    return out


@router.get("/storm-events/{storm_id}/summary.pdf", operation_id="getStormSummaryPdf")
async def storm_summary_pdf(storm_id: Annotated[str, Path(pattern=STM)], request: Request,
                            p: Principal = Depends(permit("kpi.read")),
                            tz: Annotated[str, Query(max_length=64)] = "UTC",
                            photos: Annotated[int, Query(ge=0, le=48)] = 24):
    try:
        ZoneInfo(tz)
    except (ZoneInfoNotFoundError, ValueError):
        raise ApiError(400, "invalid_request", f"unknown time zone {tz!r}; use an IANA name such as "
                                               "America/Chicago") from None
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        storm = await load_storm(conn, storm_id)
        now = (await (await conn.execute("SELECT now() AS t")).fetchone())["t"].astimezone(timezone.utc)
        who = await (await conn.execute("SELECT display_name FROM app.app_user WHERE id = %s",
                                        (p.user_id,))).fetchone()
        s = await gather(conn, dict(storm), now, tz, (who and who["display_name"]) or p.sub, photos)
        await audit.record(conn, p.org_id, str(p.user_id), "export.storm_summary", storm_id,
                           {"format": "pdf", "faults": s["counted"], "photos": len(s["photos"]), "tz": tz},
                           request.state.request_id)
    images = await load_images(request, str(p.org_id), s["photos"])
    body = await anyio.to_thread.run_sync(render, s, images)
    name = f"birdseye-storm-summary-{storm_id}-{now.strftime('%Y%m%dT%H%M%SZ')}.pdf"
    return Response(body, media_type="application/pdf", headers={
        "Content-Disposition": f'attachment; filename="{name}"', "Cache-Control": "private, no-store"})
