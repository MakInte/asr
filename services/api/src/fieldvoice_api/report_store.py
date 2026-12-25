"""Report rows: rendering, the stub result, and the urgent placeholder (09 §2.3 S9, §4.7).

A report row keeps its review-bundle object in `body`; the columns (version, type, severity, urgent,
review state) are authoritative and overwrite the same keys of `body` when rendered.
"""

from __future__ import annotations

from typing import Any

import psycopg
from psycopg.types.json import Jsonb

from . import clouds, feed
from .clouds import AFTER_START_NS, FIX_MAX_AGE_NS

SEVERITY_RANK = {"info": 0, "low": 1, "medium": 2, "high": 3, "critical": 4}
PLACEHOLDER_TYPE = "generic.hazard@1.0.0"


def render(row: dict[str, Any]) -> dict[str, Any]:
    out = dict(row["body"])
    out.update(id=row["id"], version=row["version"], type=row["report_type"], severity=row["severity"],
               urgent=row["urgent"], review_state=row["review_state"])
    return out


def etag(version: int) -> str:
    return f'"{version}"'


async def session_reports(conn: psycopg.AsyncConnection, sid: str) -> list[dict[str, Any]]:
    rows = await (await conn.execute(
        "SELECT * FROM app.report WHERE session_id = %s ORDER BY ord, created_at, id", (sid,))).fetchall()
    return [render(r) for r in rows]


def _columns(report: dict[str, Any]) -> tuple[dict[str, Any], tuple]:
    body = {k: v for k, v in report.items()
            if k not in ("id", "version", "type", "severity", "urgent", "review_state")}
    return body, (report["type"], report["severity"], bool(report["urgent"]), report["review_state"])


async def create_stub_result(conn, session: dict[str, Any], fixture: str, bundle: dict[str, Any]) -> bool:
    """Store a fixture as the session's result. False if another request stored one first."""
    return await create_result(conn, session, f"stub:{fixture}", bundle) is not None


async def create_result(conn, session: dict[str, Any], source: str, bundle: dict[str, Any]) -> list[str] | None:
    """Store a review bundle as the session's result: the ids of its reports in order, or None if a result
    was stored first (by a stub fetch, or an earlier run of the same job).

    An urgent placeholder (09 §4.7) is upgraded in place by the first report rather than duplicated:
    the result may raise severity but never lower it, urgency stays, and a review the worker already
    made (confirm, cancel) is kept.
    """
    sid = session["id"]
    ins = await (await conn.execute(
        """INSERT INTO app.session_result (org_id, session_id, source, outcome, transcript, answer)
           VALUES (%s, %s, %s, %s, %s, %s) ON CONFLICT DO NOTHING RETURNING session_id""",
        (session["org_id"], sid, source, bundle["session"].get("outcome"),
         Jsonb(bundle.get("transcript")) if bundle.get("transcript") is not None else None,
         Jsonb(bundle.get("answer")) if bundle.get("answer") is not None else None))).fetchone()
    if ins is None:
        return None
    ids: list[str] = []
    reports = list(bundle.get("reports") or [])
    placeholders = await (await conn.execute(
        "SELECT * FROM app.report WHERE session_id = %s AND placeholder ORDER BY created_at FOR UPDATE",
        (sid,))).fetchall()
    if placeholders and reports and bundle["session"].get("outcome") == "report":
        ph, first = placeholders[0], reports.pop(0)
        body, (rtype, severity, urgent, state) = _columns(first)
        if SEVERITY_RANK[ph["severity"]] > SEVERITY_RANK[severity]:
            severity = ph["severity"]
        if ph["review_state"] != "machine_draft":
            state = ph["review_state"]
        await conn.execute(
            """UPDATE app.report SET body = %s, report_type = %s, severity = %s, urgent = true, review_state = %s,
                   placeholder = false, version = version + 1, updated_at = now() WHERE id = %s""",
            (Jsonb(body), rtype, severity, state, ph["id"]))
        ids.append(ph["id"])
    for ord_, report in enumerate(reports, start=1):
        body, (rtype, severity, urgent, state) = _columns(report)
        row = await (await conn.execute(
            """INSERT INTO app.report (org_id, session_id, user_id, ord, report_type, severity, urgent, review_state, body)
               VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s) RETURNING id""",
            (session["org_id"], sid, session["user_id"], ord_, rtype, severity, urgent, state, Jsonb(body)))).fetchone()
        ids.append(row["id"])
    await feed.report_submitted(conn, session["org_id"], ids)   # T7.14
    from . import embed

    from . import protocols

    if ids:
        await embed.enqueue(conn, session["org_id"], "transcript", sid)   # for search
    for rid in ids:                                             # T7.25: its vector, once this commits
        await embed.enqueue(conn, session["org_id"], "report", rid)
        await protocols.enqueue_refs(conn, session["org_id"], rid)   # T7.26: the procedures that apply
    return ids


async def stub_result(conn, sid: str) -> dict[str, Any] | None:
    return await (await conn.execute("SELECT * FROM app.session_result WHERE session_id = %s", (sid,))).fetchone()


# ---- urgent placeholder (09 §4.7, 12 R7) ------------------------------------------------------


async def latest_fix(conn, device_id, boot: int, mono_ns: int) -> dict[str, Any] | None:
    return await (await conn.execute(
        """SELECT ST_X(geom::geometry) AS lon, ST_Y(geom::geometry) AS lat, accuracy_m FROM app.device_trail
           WHERE device_id = %s AND boot = %s AND t_mono_ns BETWEEN %s AND %s
           ORDER BY t_mono_ns DESC LIMIT 1""",
        (device_id, boot, mono_ns - FIX_MAX_AGE_NS, mono_ns + AFTER_START_NS))).fetchone()


async def create_placeholder(conn, session: dict[str, Any], opened, *, throttled: bool) -> None:
    """An unconfirmed urgent report, visible at once (09 §4.7). A throttled hint still gets one: a hazard is
    never dropped, only the notification is suppressed (12 R7)."""
    location = await clouds.locate(conn, session["device_id"], opened.boot, opened.start.mono_ns)   # T7.29
    body = {
        "auto_accept_eligible": False,
        "title": "Urgent hazard (unconfirmed)",
        "fields": {"source": "urgent_hint", "trigger": opened.start.trigger},
        "slots": [],
        "location": location,
        "confidence": {"overall": 0.0},
        "review_policy": {"kind": "explicit", "offer_escalation": True},
        "spoken_summary": "Urgent hazard flagged. Supervisors can see it as unconfirmed until your report is processed.",
    }
    cur = await conn.execute(
        """INSERT INTO app.report (org_id, session_id, user_id, report_type, severity, urgent, review_state,
               placeholder, notify, body)
           VALUES (%s, %s, %s, %s, 'high', true, 'machine_draft', true, %s, %s) RETURNING id""",
        (session["org_id"], session["id"], session["user_id"], PLACEHOLDER_TYPE, not throttled, Jsonb(body)))
    await feed.report_submitted(conn, session["org_id"], [(await cur.fetchone())["id"]])   # T7.14
