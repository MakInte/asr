"""Prints the drive test's report (build/drive-report.json) as a short readable summary."""

from __future__ import annotations

import json
import sys
from pathlib import Path


def main(path: str) -> int:
    r = json.loads(Path(path).read_text())
    p = r.get("phone", {})
    line = lambda k, v: print(f"  {k:<34} {v}")  # noqa: E731
    print("drive test")
    line("org shift_trail_upload", r.get("ids", {}).get("shift_trail_upload", "-"))
    for leg in ("depart", "approach", "away"):
        d = p.get(leg)
        if d:
            line(f"{leg}", f"{d.get('seconds')} s, {d.get('metres')} m, phone fixes {d.get('phone_fixes', '-')}, "
                           f"phone top {d.get('phone_top_speed_mps', '-')} m/s")
    if "depart" in p:
        line("fixes with a heading (depart)", p["depart"].get("phone_fixes_with_bearing"))
    vr = p.get("voice_report", {})
    if vr:
        line("voice report", f"{vr.get('report_type')} urgent={vr.get('urgent')} ({vr.get('session_id')})")
    fp = p.get("fast_path", {})
    if fp:
        line("urgent fast path", f"placed faults {len(fp.get('placed_faults', []))}, unplaced at the open={fp.get('unplaced_at_open')}, classified on confirm={fp.get('classified')}")
    t = p.get("trail_after_report") or r.get("trail") or {}
    if t:
        line("server trail after the report", f"{t.get('points')} points, {t.get('moving')} moving, max "
             f"{t.get('max_speed_mps')} m/s, max gap {t.get('max_gap_s')} s / {t.get('max_hop_m')} m, tiers {t.get('tiers')}")
    te = p.get("trail_at_end", {})
    if te:
        line("server trail at the end", f"{te.get('points')} points, max gap {te.get('max_gap_s')} s, tiers {te.get('tiers')}")
    ca = p.get("crew_alert", {})
    if ca:
        line("roadblock alert", f"notified {ca.get('notified')}, on the stream after {ca.get('stream_latency_ms')} ms")
    wo = p.get("work_order", {})
    if wo:
        line("work order", f"{wo.get('status')}; work_order after {wo.get('work_order_latency_ms')} ms, "
                           f"hazard_flag after {wo.get('hazard_flag_latency_ms')} ms")
    aw = p.get("away", {})
    if aw.get("tree_distances_m"):
        ds = aw["tree_distances_m"]
        line("tree distance while driving away", f"{ds[0]:.0f} → {ds[-1]:.0f} m ({len(ds)} samples)")
    cov = p.get("coverage") or r.get("coverage") or {}
    if cov:
        line("patrol coverage", f"{cov.get('spans_patrolled')}/{cov.get('spans')} spans, share {cov.get('share')}, "
                                f"{cov.get('trail_points')} trail points")
        for s in cov.get("per_street", []):
            line(f"  {s['street']}", f"{s['patrolled']}/{s['spans']}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1]))
