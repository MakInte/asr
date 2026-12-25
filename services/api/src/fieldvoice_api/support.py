"""Report a problem (plan 14 T6.21): `POST /support/tickets` and `GET /support/tickets`.

The body is support-ticket.schema.json, closed to content: the worker's description, app and Android
versions, the phone's newest log lines (already redacted on the phone) and upload-queue counts. The model
below mirrors the schema with extra fields forbidden, so a transcript, a location or an ID has nowhere to
go. A worker lists only their own tickets, with status and support's replies, never the logs they sent.
"""

from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, Depends, Request
from fastapi.responses import JSONResponse
from psycopg.types.json import Jsonb
from pydantic import BaseModel, ConfigDict, Field, ValidationError

from . import audit
from .auth import READ
from .db import Database, Principal
from .deps import db, require
from .problems import ApiError
from .sessions import read_json, require_media_type, validation_errors

router = APIRouter(tags=["support"])

MAX_TICKET_BYTES = 512 * 1024
LIST_LIMIT = 50

Count = Annotated[int, Field(ge=0)]


class _Closed(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


class QueueState(_Closed):
    sessions_pending: Count
    chunks_pending: Count
    revisions_pending: Count
    metrics_pending: Count
    oldest_pending_age_s: Count | None = None


class TicketBody(_Closed):
    description: Annotated[str, Field(min_length=1, max_length=4000)]
    app_version: Annotated[str, Field(pattern=r"^[0-9A-Za-z][0-9A-Za-z.+_-]{0,31}$")]
    os_version: Annotated[str, Field(pattern=r"^[1-9][0-9]{1,2}$")]
    logs: Annotated[list[Annotated[str, Field(max_length=2000)]], Field(max_length=200)]
    queue: QueueState


def ticket_json(row: dict) -> dict:
    return {"id": str(row["id"]), "status": row["status"], "description": row["description"],
            "created_at": row["created_at"].isoformat(), "replies": row["replies"]}


@router.post("/support/tickets", operation_id="postSupportTicket")
async def post_support_ticket(request: Request, p: Principal = Depends(require(READ)),
                              database: Database = Depends(db)):
    require_media_type(request, "application/json")
    raw = await read_json(request, MAX_TICKET_BYTES)
    try:
        body = TicketBody.model_validate(raw)
    except ValidationError as e:
        raise ApiError(422, "schema_invalid_fields", "not a support ticket", errors=validation_errors(e)) from e
    async with database.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(
            """INSERT INTO app.support_ticket (org_id, user_id, description, app_version, os_version, logs, queue)
               VALUES (%s, %s, %s, %s, %s, %s, %s) RETURNING id, status, description, created_at, replies""",
            (p.org_id, p.user_id, body.description, body.app_version, body.os_version, Jsonb(body.logs),
             Jsonb(body.queue.model_dump(exclude_none=True))))).fetchone()
        await audit.record(conn, p.org_id, str(p.user_id), "support.ticket_opened", str(row["id"]), {},
                           request.state.request_id)
    return JSONResponse(ticket_json(row), status_code=201)


@router.get("/support/tickets", operation_id="listSupportTickets")
async def list_support_tickets(request: Request, p: Principal = Depends(require(READ)),
                               database: Database = Depends(db)):
    async with database.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            """SELECT id, status, description, created_at, replies FROM app.support_ticket
               WHERE user_id = %s ORDER BY created_at DESC LIMIT %s""", (p.user_id, LIST_LIMIT))).fetchall()
    return {"tickets": [ticket_json(r) for r in rows]}
