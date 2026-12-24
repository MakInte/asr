"""The hazard fast path (plan 3.2, X4): an urgent session is on the map before anyone has transcribed it.

When a session opens with `urgent_hint` (or gets it later), sessions.py makes the unconfirmed placeholder
report (09 §4.7) and, in the same transaction, defers `fv:hazard_fast_path` on the `safety` queue. The job
files an unconfirmed fault (`unclassified_hazard`, high) at the placeholder's position, linked to it, and
tells devices near it (high priority). It needs only the hint and the phone's last fix: no audio, no
speech recognition. A throttled hint (12 R7) still files the fault but alerts no one.

The phone's fix may come after the open: it sends the minutes before the hint as a lead-in trail batch
right after it (devices.py), and a shift batch or the report's own slice may follow. [place_late] then
gives the placeholder that fix, and the job runs again (`late`), so the fault is on the map anyway.

When extraction finishes (pipeline/jobs.py), `classify` gives that fault the hazard type the worker
named and raises its severity if the report is graver; it is never lowered. When the worker confirms the
report (faults.flag_from_report), the same again from the confirmed report, and a fault still `reported` moves
to the confirmed pin.
"""

from __future__ import annotations

import hashlib
from uuid import UUID

from psycopg.types.json import Jsonb

from . import audit, clouds, feed, jobqueue
from .db import Principal
from .events import emit_both

UNCLASSIFIED = "unclassified_hazard"
SEVERITY_RANK = {"info": 0, "low": 1, "medium": 2, "high": 3, "critical": 4}


#: How long after the open a fix that arrives late still places an urgent placeholder.
LATE_WINDOW = "1 hour"


async def enqueue(conn, session: dict, throttled: bool, late: bool = False) -> None:
    args = {"org_id": str(session["org_id"]), "session_id": session["id"], "throttled": throttled}
    await jobqueue.enqueue(conn, "fv:hazard_fast_path", queue="safety", args={**args, "late": True} if late else args,
                           key=f"fastpath{'-late' if late else ''}:{session['id']}")


async def place_late(conn, device_id: UUID) -> int:
    """Urgent placeholders of [device_id] that had no fix when their session opened, placed now that trail
    points arrived (in the caller's transaction, after it stored them); the fast path runs again for each.
    Only the fix the placeholder would have used counts: the same boot, at most 10 min before the start."""
    rows = await (await conn.execute(
        f"""SELECT s.org_id, s.id, s.open_body, s.urgent_throttled, r.id AS report_id, r.body
            FROM app.session s JOIN app.report r ON r.org_id = s.org_id AND r.session_id = s.id AND r.placeholder
            WHERE s.device_id = %s AND s.urgent_hint AND s.created_at > now() - interval '{LATE_WINDOW}'
              AND r.body #> '{{location,point}}' IS NULL
            FOR UPDATE OF r""", (device_id,))).fetchall()
    placed = 0
    for row in rows:
        start = row["open_body"].get("start") or {}
        if "mono_ns" not in start or "boot" not in row["open_body"]:
            continue
        location = await clouds.locate(conn, device_id, row["open_body"]["boot"], start["mono_ns"])   # T7.29
        if location["verdict"] == "unresolved":
            continue
        await conn.execute(
            "UPDATE app.report SET body = %s, version = version + 1, updated_at = now() WHERE id = %s",
            (Jsonb({**row["body"], "location": location}), row["report_id"]))
        await enqueue(conn, row, row["urgent_throttled"], late=True)
        placed += 1
    return placed


def _principal(session: dict) -> Principal:
    return Principal(session["org_id"], session["user_id"], ("field_worker",), frozenset(), "")


@jobqueue.tasks.task(name="hazard_fast_path", queue="safety")
async def hazard_fast_path(org_id: str, session_id: str, throttled: bool = False, late: bool = False) -> None:
    from .crewalerts import notify_near
    from .faults import file_flag

    res = jobqueue.resources()
    org = UUID(org_id)
    async with res.db.tx(org) as conn:
        if not await jobqueue.step(conn, org, session_id, "fast_path_late" if late else "fast_path"):
            return
        # Locked: the open's run and the late one (a fix right after the open) can start together; the second
        # waits here and then finds the first one's flag.
        session = await (await conn.execute("SELECT * FROM app.session WHERE id = %s FOR UPDATE",
                                            (session_id,))).fetchone()
        ph = await (await conn.execute(
            "SELECT id, body FROM app.report WHERE session_id = %s ORDER BY placeholder DESC, created_at LIMIT 1",
            (session_id,))).fetchone()
        if session is None or ph is None:
            return
        point = (ph["body"].get("location") or {}).get("point")
        if point is None:
            # No fix yet: nothing to put on a map. The report is still urgent and visible to supervisors, and
            # a fix that arrives later places it (place_late).
            if not late:
                await audit.record(conn, org, "system:fast_path", "fault.fast_path_unplaced", session_id, None, "")
            return
        exists = await (await conn.execute("SELECT 1 FROM app.hazard_flag WHERE report_id = %s", (ph["id"],))).fetchone()
        if exists:
            return
        lon, lat = point["coordinates"]
        await file_flag(conn, _principal(session), hazard_type=UNCLASSIFIED, severity="high", lon=lon, lat=lat,
                        note="Urgent voice report, not yet transcribed", report_id=ph["id"],
                        key=f"urgent:{session_id}",
                        request_sha256=hashlib.sha256(f"urgent:{session_id}".encode()).digest(), request_id="")
        if not throttled:
            await notify_near(conn, org, lon, lat, "hazard_flag", exclude_device=session["device_id"])


async def classify(conn, session: dict, report_id: str, hazard_type: str | None, severity: str,
                   point: tuple[float, float] | None = None, actor: str = "system:pipeline") -> dict | None:
    """The fault already filed for this report, given what extraction found; None if there is none.

    With [point], the confirmed report's pin (faults.flag_from_report), a fault still `reported` moves there: the
    fast path placed it at the phone's fix when the worker started speaking, the confirmed pin is where the
    worker says the hazard is. Once dispatch has acted on it, it stays put."""
    lon, lat = point if point else (None, None)
    flag = await (await conn.execute(
        """SELECT id, version, hazard_type, severity, status,
                  CASE WHEN %s::float8 IS NULL THEN 0
                       ELSE ST_Distance(geom, ST_SetSRID(ST_MakePoint(%s, %s), 4326)::geography) END AS off_m
           FROM app.hazard_flag WHERE report_id = %s FOR UPDATE""",
        (lon, lon, lat, report_id))).fetchone()
    if flag is None:
        return None
    new_type = hazard_type if hazard_type and flag["hazard_type"] == UNCLASSIFIED else flag["hazard_type"]
    new_sev = max(flag["severity"], severity or flag["severity"], key=SEVERITY_RANK.__getitem__)
    move = point is not None and flag["status"] == "reported" and flag["off_m"] > 1.0
    if (new_type, new_sev) == (flag["hazard_type"], flag["severity"]) and not move:
        return flag
    note = f"classified from the voice report: {new_type}, {new_sev}" + (
        f"; moved {flag['off_m']:.0f} m to the confirmed pin" if move else "")
    await conn.execute(
        """UPDATE app.hazard_flag SET hazard_type = %s, severity = %s,
                  geom = CASE WHEN %s THEN ST_SetSRID(ST_MakePoint(%s, %s), 4326)::geography ELSE geom END,
                  version = version + 1, updated_at = now()
           WHERE id = %s""", (new_type, new_sev, move, lon, lat, flag["id"]))
    await conn.execute(
        """INSERT INTO app.hazard_flag_revision (org_id, flag_id, version, from_status, to_status, actor, note,
                                                 request_sha256)
           VALUES (%s, %s, %s, %s, %s, %s, %s, %s)""",
        (session["org_id"], flag["id"], flag["version"] + 1, flag["status"], flag["status"], session["user_id"], note,
         hashlib.sha256(f"classify:{report_id}:{flag['version']}".encode()).digest()))
    await audit.record(conn, session["org_id"], actor, "fault.classified", flag["id"],
                       {"hazard_type": new_type, "severity": new_sev, **({"moved_m": round(flag["off_m"])} if move else {})},
                       "")
    await feed.fault_changed(conn, session["org_id"], flag["id"], None,
                             "classified from the voice report" + (", moved to the confirmed pin" if move else ""),
                             from_status=flag["status"])   # T7.14
    from .links import suggest_duplicate   # T7.20: now that its type or place is known

    await suggest_duplicate(conn, session["org_id"], flag["id"])
    from .linking import enqueue as find_links   # T7.22

    await find_links(conn, session["org_id"], flag["id"])
    await emit_both(conn, session["org_id"], "hazard_flag")
    return {**flag, "hazard_type": new_type, "severity": new_sev}
