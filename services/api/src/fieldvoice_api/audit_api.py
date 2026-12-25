"""The audit log for records officers and SIEMs (plan 5.4): checkpoints, daily anchor files, event export.

* `GET /audit/checkpoints`: the 15-minute checkpoints with their time-stamp tokens, and the TSA certificate;
  oldest first, or newest first with `order=desc` (page back with `before_seq`).
* `GET /audit/anchors`, `GET /audit/anchors/{day}`: the signed daily anchor files (`anchoring.py`); the
  records officer downloads each and keeps it off the appliance.
* `GET /audit/events?after_seq=N&format=jsonl|syslog`: events after N, oldest first, as JSON lines or
  RFC 5424 syslog lines, for a SIEM that pulls (or one that receives `FV_SIEM_SYSLOG` pushes). The JSON lines
  are what `tools/birdseye-verify.py audit` checks against the anchor files.

Admins and auditors only. An export is audited at most once an hour per caller, since a SIEM polls every
minute and each event would otherwise bring the next.
"""

from __future__ import annotations

import socket
from datetime import date
from typing import Annotated, Any, Literal

from cryptography.hazmat.primitives import serialization
from fastapi import APIRouter, Depends, Path, Query, Request, Response

from . import anchoring, audit
from . import tsa as tsa_mod
from .access import permit
from .db import Principal
from .problems import not_found

router = APIRouter(tags=["audit"])

EXPORT_AUDIT_EVERY = "1 hour"


def _cert_pem(request: Request) -> str | None:
    cert = tsa_mod.cert_from_settings(request.app.state.settings)
    return cert.public_bytes(serialization.Encoding.PEM).decode() if cert else None


@router.get("/audit/checkpoints", operation_id="listAuditCheckpoints")
async def list_checkpoints(request: Request, p: Principal = Depends(permit("audit.read")),
                           after_seq: Annotated[int, Query(ge=0)] = 0,
                           before_seq: Annotated[int | None, Query(ge=1)] = None,
                           order: Annotated[Literal["asc", "desc"], Query()] = "asc",
                           limit: Annotated[int, Query(ge=1, le=1000)] = 100) -> dict[str, Any]:
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            f"SELECT {anchoring.CHECKPOINT_COLUMNS} FROM app.audit_checkpoint WHERE org_id = %s AND seq > %s "
            "AND (%s::bigint IS NULL OR seq < %s) "
            f"ORDER BY seq {'DESC' if order == 'desc' else 'ASC'} LIMIT %s",
            (p.org_id, after_seq, before_seq, before_seq, limit))).fetchall()
    return {"checkpoints": [anchoring.checkpoint_json(p.org_id, r) for r in rows],
            "tsa_certificate": _cert_pem(request)}


@router.get("/audit/anchors", operation_id="listAuditAnchors")
async def list_anchors(request: Request, p: Principal = Depends(permit("audit.read")),
                       limit: Annotated[int, Query(ge=1, le=400)] = 31) -> dict[str, Any]:
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            "SELECT day, checkpoints, at FROM app.audit_anchor_file WHERE org_id = %s ORDER BY day DESC LIMIT %s",
            (p.org_id, limit))).fetchall()
    return {"anchors": [{"day": r["day"].isoformat(), "checkpoints": r["checkpoints"], "made_at": r["at"]}
                        for r in rows]}


@router.get("/audit/anchors/{day}", operation_id="getAuditAnchor")
async def get_anchor(day: Annotated[date, Path()], request: Request,
                     p: Principal = Depends(permit("audit.read"))) -> Response:
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute("SELECT jws FROM app.audit_anchor_file WHERE org_id = %s AND day = %s",
                                        (p.org_id, day))).fetchone()
        if row is None:
            raise not_found("anchor file")
        await audit.record(conn, p.org_id, str(p.user_id), "audit.anchor_downloaded", day.isoformat(), None,
                           request.state.request_id)
    return Response(row["jws"], media_type="application/jose", headers={
        "Content-Disposition": f'attachment; filename="audit-anchor-{day.isoformat()}.jws"'})


@router.get("/audit/events", operation_id="exportAuditEvents")
async def export_events(request: Request, p: Principal = Depends(permit("audit.read")),
                        after_seq: Annotated[int, Query(ge=0)] = 0,
                        limit: Annotated[int, Query(ge=1, le=10000)] = 1000,
                        format: Annotated[Literal["jsonl", "syslog"], Query()] = "jsonl") -> Response:
    settings = request.app.state.settings
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            "SELECT * FROM app.audit_event WHERE org_id = %s AND seq > %s ORDER BY seq LIMIT %s",
            (p.org_id, after_seq, limit))).fetchall()
        recent = await (await conn.execute(
            f"""SELECT 1 FROM app.audit_event WHERE org_id = %s AND seq > coalesce(
                  (SELECT max(seq) FROM app.audit_event WHERE org_id = %s), 0) - 10000
                AND action = 'audit.exported' AND actor = %s AND at > now() - interval '{EXPORT_AUDIT_EVERY}'
                LIMIT 1""", (p.org_id, p.org_id, str(p.user_id)))).fetchone()
        if recent is None:
            await audit.record(conn, p.org_id, str(p.user_id), "audit.exported", "audit_event",
                               {"after_seq": after_seq, "events": len(rows), "format": format},
                               request.state.request_id)
    if format == "syslog":
        host = settings.siem_hostname or socket.gethostname()
        body, media = "".join(anchoring.syslog(r, host) + "\n" for r in rows), "text/plain; charset=utf-8"
    else:
        body, media = "".join(anchoring.jsonl(r) + "\n" for r in rows), "application/x-ndjson"
    last = rows[-1]["seq"] if rows else after_seq
    return Response(body, media_type=media, headers={"Fv-Last-Seq": str(last), "Cache-Control": "no-store"})
