"""The hazard fast path (plan 3.2, X4): an urgent session is on the map before anyone has transcribed it.

When a session opens with `urgent_hint` (or gets it later), sessions.py makes the unconfirmed placeholder
report (09 §4.7) and, in the same transaction, defers `fv:hazard_fast_path` on the `safety` queue. The job
files an unconfirmed fault (`unclassified_hazard`, high) at the placeholder's position, linked to it, and
tells devices near it (high priority). It needs only the hint and the phone's last fix: no audio, no
speech recognition. A throttled hint (12 R7) still files the fault but alerts no one.

When extraction finishes (pipeline/jobs.py), `classify` gives that fault the hazard type the worker
named and raises its severity if the report is graver; it is never lowered.
"""

from __future__ import annotations

import hashlib
from uuid import UUID

from . import audit, jobqueue
from .db import Principal
from .events import emit_both

UNCLASSIFIED = "unclassified_hazard"
SEVERITY_RANK = {"info": 0, "low": 1, "medium": 2, "high": 3, "critical": 4}


async def enqueue(conn, session: dict, throttled: bool) -> None:
    await jobqueue.enqueue(conn, "fv:hazard_fast_path", queue="safety",
                           args={"org_id": str(session["org_id"]), "session_id": session["id"], "throttled": throttled},
                           key=f"fastpath:{session['id']}")


def _principal(session: dict) -> Principal:
    return Principal(session["org_id"], session["user_id"], ("field_worker",), frozenset(), "")


@jobqueue.tasks.task(name="hazard_fast_path", queue="safety")
async def hazard_fast_path(org_id: str, session_id: str, throttled: bool = False) -> None:
    from .crewalerts import notify_near
    from .faults import file_flag

    res = jobqueue.resources()
    org = UUID(org_id)
    async with res.db.tx(org) as conn:
        if not await jobqueue.step(conn, org, session_id, "fast_path"):
            return
        session = await (await conn.execute("SELECT * FROM app.session WHERE id = %s", (session_id,))).fetchone()
        ph = await (await conn.execute(
            "SELECT id, body FROM app.report WHERE session_id = %s ORDER BY placeholder DESC, created_at LIMIT 1",
            (session_id,))).fetchone()
        if session is None or ph is None:
            return
        point = (ph["body"].get("location") or {}).get("point")
        if point is None:
            # No fix yet: nothing to put on a map. The report is still urgent and visible to supervisors.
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


async def classify(conn, session: dict, report_id: str, hazard_type: str | None, severity: str) -> dict | None:
    """The fault already filed for this report, given what extraction found; None if there is none."""
    flag = await (await conn.execute(
        "SELECT id, version, hazard_type, severity, status FROM app.hazard_flag WHERE report_id = %s FOR UPDATE",
        (report_id,))).fetchone()
    if flag is None:
        return None
    new_type = hazard_type if hazard_type and flag["hazard_type"] == UNCLASSIFIED else flag["hazard_type"]
    new_sev = max(flag["severity"], severity, key=SEVERITY_RANK.__getitem__)
    if (new_type, new_sev) == (flag["hazard_type"], flag["severity"]):
        return flag
    note = f"classified from the voice report: {new_type}, {new_sev}"
    await conn.execute(
        "UPDATE app.hazard_flag SET hazard_type = %s, severity = %s, version = version + 1, updated_at = now() "
        "WHERE id = %s", (new_type, new_sev, flag["id"]))
    await conn.execute(
        """INSERT INTO app.hazard_flag_revision (org_id, flag_id, version, from_status, to_status, actor, note,
                                                 request_sha256)
           VALUES (%s, %s, %s, %s, %s, %s, %s, %s)""",
        (session["org_id"], flag["id"], flag["version"] + 1, flag["status"], flag["status"], session["user_id"], note,
         hashlib.sha256(f"classify:{report_id}".encode()).digest()))
    await audit.record(conn, session["org_id"], "system:pipeline", "fault.classified", flag["id"],
                       {"hazard_type": new_type, "severity": new_sev}, "")
    await emit_both(conn, session["org_id"], "hazard_flag")
    return {**flag, "hazard_type": new_type, "severity": new_sev}
