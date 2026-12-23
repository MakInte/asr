"""Dispatch messages to scouters (Rscribe plan T7.16).

A dispatcher or supervisor (`message.send`) sends a short text to scouters by name, or to a crew (expanded to
its current members when sent). The phones speak it (T7.17) and report back with receipts.

    POST /messages                       send; 201 with the message and one receipt per recipient
    GET  /messages?to&from&crew_id&ref   the console's list (`message.read`), newest first, paged by id
    GET  /messages/{id}                  one message with every recipient's receipt
    GET  /devices/{id}/messages?after    the phone's inbox: messages to its user, oldest first, unexpired
    POST /messages/{id}/receipts         the recipient's phone: delivered, spoken, acknowledged (and a reply)

Delivery: each recipient gets a device `message` event (high), which carries no content; the phone then reads
its inbox after the newest message it has. The console gets a dashboard `message` event on every send and
receipt, and a feed item for each step (sent, delivered, spoken, acknowledged).

Evidence: a message is never changed. The audit chain records `message.sent` (recipients, priority, refs and
the text's SHA-256) and each receipt step (`message.delivered`, `.spoken`, `.acknowledged`, with the reply's
SHA-256), and the evidence pack of a work order carries the messages that refer to it, its faults or its
reports, with their receipts (evidence.py).

Receipts: each time is set once (a later report of the same step changes nothing); acknowledging also marks
delivered. A reply comes with, or after, the acknowledgement. Times may not be more than 5 minutes ahead of
the server's clock. A receipt for an expired message is still taken: it records what happened.
"""

from __future__ import annotations

import hashlib
from datetime import datetime, timedelta, timezone
from typing import Annotated, Any, Literal
from uuid import UUID

from fastapi import APIRouter, Depends, Path, Query, Request
from fastapi.responses import JSONResponse
from pydantic import AwareDatetime, BaseModel, ConfigDict, Field, model_validator

from . import audit, events, feed
from .access import permit
from .auth import READ
from .db import Database, Principal
from .deps import db, require
from .problems import ApiError, not_found

router = APIRouter(tags=["dispatch"])

MSG_RE = r"^msg_[0-9a-f]{32}$"
CRW_RE = r"^crw_[0-9a-f]{32}$"
REF_RE = r"^(flt|rpt|wo)_[0-9a-f]{32}$"
MAX_RECIPIENTS = 200
MAX_EXPIRY = timedelta(days=7)
INBOX_LOOKBACK = timedelta(hours=24)   # a phone with no cursor gets the last day's messages
FUTURE_SLACK = timedelta(minutes=5)
HEADLINE_TEXT = 120
STEPS = ("delivered", "spoken", "acknowledged")


def _iso(v: datetime | None) -> str | None:
    return v.astimezone(timezone.utc).isoformat().replace("+00:00", "Z") if v else None


def _sha(text: str) -> bytes:
    return hashlib.sha256(text.encode()).digest()


def _clip(text: str, n: int = HEADLINE_TEXT) -> str:
    return text if len(text) <= n else text[: n - 1].rstrip() + "…"


# ---- bodies ----------------------------------------------------------------------------------------


class Refs(BaseModel):
    model_config = ConfigDict(extra="forbid")
    flag_id: Annotated[str, Field(pattern=r"^flt_[0-9a-f]{32}$")] | None = None
    report_id: Annotated[str, Field(pattern=r"^rpt_[0-9a-f]{32}$")] | None = None
    work_order_id: Annotated[str, Field(pattern=r"^wo_[0-9a-f]{32}$")] | None = None


class MessageBody(BaseModel):
    model_config = ConfigDict(extra="forbid")
    to_user_ids: Annotated[list[UUID], Field(min_length=1, max_length=MAX_RECIPIENTS)] | None = None
    crew_id: Annotated[str, Field(pattern=CRW_RE)] | None = None
    text: Annotated[str, Field(min_length=1, max_length=500)]
    priority: Literal["normal", "urgent"] = "normal"
    refs: Refs | None = None
    source_recommendation_id: Annotated[str, Field(pattern=r"^[A-Za-z0-9_-]{1,64}$")] | None = None
    expires_at: AwareDatetime | None = None

    @model_validator(mode="after")
    def _someone(self) -> MessageBody:
        if self.to_user_ids is None and self.crew_id is None:
            raise ValueError("give to_user_ids, crew_id or both")
        if not self.text.strip():
            raise ValueError("text is blank")
        return self


class ReceiptBody(BaseModel):
    model_config = ConfigDict(extra="forbid")
    device_id: UUID
    delivered_at: AwareDatetime | None = None
    spoken_at: AwareDatetime | None = None
    acknowledged_at: AwareDatetime | None = None
    ack_via: Literal["voice", "button"] | None = None
    reply: Annotated[str, Field(min_length=1, max_length=500)] | None = None

    @model_validator(mode="after")
    def _steps(self) -> ReceiptBody:
        if (self.acknowledged_at is None) != (self.ack_via is None):
            raise ValueError("acknowledged_at and ack_via go together")
        if self.delivered_at is None and self.spoken_at is None and self.acknowledged_at is None \
                and self.reply is None:
            raise ValueError("nothing to record")
        if self.reply is not None and not self.reply.strip():
            raise ValueError("reply is blank")
        return self


# ---- reading ---------------------------------------------------------------------------------------

MESSAGE_SQL = """
SELECT m.*, u.display_name AS from_name, c.name AS crew_name
FROM app.dispatch_message m
JOIN app.app_user u ON u.org_id = m.org_id AND u.id = m.from_user
LEFT JOIN app.crew c ON c.org_id = m.org_id AND c.id = m.crew_id"""

RECEIPTS_SQL = """
SELECT r.*, u.display_name FROM app.message_receipt r
JOIN app.app_user u ON u.org_id = r.org_id AND u.id = r.user_id
WHERE r.message_id = ANY(%s) ORDER BY u.display_name, r.user_id"""


def _receipt(r: dict[str, Any]) -> dict[str, Any]:
    return {"user_id": str(r["user_id"]), "display_name": r["display_name"],
            "device_id": str(r["device_id"]) if r["device_id"] else None,
            "delivered_at": _iso(r["delivered_at"]), "spoken_at": _iso(r["spoken_at"]),
            "acknowledged_at": _iso(r["acknowledged_at"]), "ack_via": r["ack_via"], "reply": r["reply"]}


def _refs(m: dict[str, Any]) -> dict[str, str]:
    return {k: m[f"ref_{k}"] for k in ("flag_id", "report_id", "work_order_id") if m[f"ref_{k}"]}


def render(m: dict[str, Any], receipts: list[dict[str, Any]], now: datetime) -> dict[str, Any]:
    mine = [_receipt(r) for r in receipts if r["message_id"] == m["id"]]
    return {
        "id": m["id"], "created_at": _iso(m["created_at"]), "from_user_id": str(m["from_user"]),
        "from_name": m["from_name"], "crew_id": m["crew_id"], "crew_name": m["crew_name"], "text": m["text"],
        "priority": m["priority"], "refs": _refs(m), "source_recommendation_id": m["source_recommendation_id"],
        "expires_at": _iso(m["expires_at"]), "expired": bool(m["expires_at"] and m["expires_at"] <= now),
        "counts": {"recipients": len(mine), **{s: sum(1 for r in mine if r[f"{s}_at"]) for s in STEPS},
                   "replied": sum(1 for r in mine if r["reply"])},
        "recipients": mine,
    }


async def _now(conn) -> datetime:
    return (await (await conn.execute("SELECT now() AS t")).fetchone())["t"]


async def _load(conn, ids: list[str]) -> tuple[list[dict], list[dict]]:
    if not ids:
        return [], []
    rows = await (await conn.execute(f"{MESSAGE_SQL} WHERE m.id = ANY(%s) ORDER BY m.id DESC", (ids,))).fetchall()
    receipts = await (await conn.execute(RECEIPTS_SQL, (ids,))).fetchall()
    return rows, receipts


# ---- sending ---------------------------------------------------------------------------------------


async def _recipients(conn, body: MessageBody) -> list[dict[str, Any]]:
    """Active users named, plus the crew's current members; 422 for anyone unknown or inactive."""
    named = sorted({str(u) for u in body.to_user_ids or []})
    rows: dict[str, dict] = {}
    if named:
        found = await (await conn.execute(
            "SELECT id::text AS id, display_name FROM app.app_user WHERE id = ANY(%s::uuid[]) AND status = 'active'",
            (named,))).fetchall()
        missing = set(named) - {r["id"] for r in found}
        if missing:
            raise ApiError(422, "unknown_recipient", "no active user with that id: " + ", ".join(sorted(missing)))
        rows.update({r["id"]: dict(r) for r in found})
    if body.crew_id:
        crew = await (await conn.execute("SELECT active FROM app.crew WHERE id = %s", (body.crew_id,))).fetchone()
        if crew is None or not crew["active"]:
            raise ApiError(422, "unknown_crew", "no active crew with that id")
        members = await (await conn.execute(
            """SELECT u.id::text AS id, u.display_name FROM app.crew_member m
               JOIN app.app_user u ON u.org_id = m.org_id AND u.id = m.user_id
               WHERE m.crew_id = %s AND m.left_at IS NULL AND u.status = 'active'""", (body.crew_id,))).fetchall()
        if not members and not named:
            raise ApiError(422, "no_recipients", "the crew has no active members")
        rows.update({r["id"]: dict(r) for r in members})
    if len(rows) > MAX_RECIPIENTS:
        raise ApiError(422, "too_many_recipients", f"at most {MAX_RECIPIENTS} recipients")
    return sorted(rows.values(), key=lambda r: (r["display_name"] or "", r["id"]))


async def _check_refs(conn, refs: Refs | None) -> None:
    if refs is None:
        return
    for table, value in (("hazard_flag", refs.flag_id), ("report", refs.report_id), ("work_order", refs.work_order_id)):
        if value and not await (await conn.execute(f"SELECT 1 FROM app.{table} WHERE id = %s", (value,))).fetchone():
            raise ApiError(422, "unknown_ref", f"no {table.replace('_', ' ')} {value} that you can see")


def _names(recipients: list[dict], crew_name: str | None) -> str:
    if crew_name:
        return f"crew {crew_name}"
    names = [r["display_name"] or "a scouter" for r in recipients]
    return names[0] if len(names) == 1 else f"{names[0]} and {len(names) - 1} more"


@router.post("/messages", operation_id="sendMessage")
async def send_message(request: Request, p: Principal = Depends(permit("message.send"))):
    from .faults import parse
    from .reports import request_hash
    from .sessions import read_json

    raw = await read_json(request, 16 * 1024)
    body: MessageBody = parse(MessageBody, raw)
    idem = request.headers.get("idempotency-key")
    if idem is not None and not 1 <= len(idem) <= 64:
        raise ApiError(400, "invalid_request", "Idempotency-Key is 1..64 characters")
    digest = request_hash("message", raw) if idem else None
    text = body.text.strip()
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        now = await _now(conn)
        if idem is not None:
            await conn.execute("SELECT pg_advisory_xact_lock(hashtextextended(%s, 0))",
                               (f"message:{p.user_id}:{idem}",))
            prev = await (await conn.execute(
                "SELECT id, request_sha256 FROM app.dispatch_message WHERE from_user = %s AND idempotency_key = %s",
                (p.user_id, idem))).fetchone()
            if prev is not None:
                if bytes(prev["request_sha256"]) != digest:
                    raise ApiError(422, "idempotency_key_reused", "this Idempotency-Key was used with another body")
                rows, receipts = await _load(conn, [prev["id"]])
                return JSONResponse(render(rows[0], receipts, now), status_code=200,
                                    headers={"Idempotent-Replayed": "true", "Cache-Control": "no-store"})
        if body.expires_at is not None and not now < body.expires_at <= now + MAX_EXPIRY:
            raise ApiError(422, "bad_expiry", "expires_at must be in the future and at most 7 days ahead")
        recipients = await _recipients(conn, body)
        await _check_refs(conn, body.refs)
        refs = body.refs or Refs()
        row = await (await conn.execute(
            """INSERT INTO app.dispatch_message (org_id, from_user, to_users, crew_id, text, text_sha256, priority,
                   ref_flag_id, ref_report_id, ref_work_order_id, source_recommendation_id, expires_at,
                   idempotency_key, request_sha256)
               VALUES (%s, %s, %s::uuid[], %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s) RETURNING id""",
            (p.org_id, p.user_id, [r["id"] for r in recipients], body.crew_id, text, _sha(text), body.priority,
             refs.flag_id, refs.report_id, refs.work_order_id, body.source_recommendation_id, body.expires_at,
             idem, digest))).fetchone()
        mid = row["id"]
        await conn.execute(
            "INSERT INTO app.message_receipt (org_id, message_id, user_id) SELECT %s, %s, unnest(%s::uuid[])",
            (p.org_id, mid, [r["id"] for r in recipients]))
        await audit.record(conn, p.org_id, str(p.user_id), "message.sent", mid,
                           {"to": [r["id"] for r in recipients], "crew_id": body.crew_id, "priority": body.priority,
                            "refs": refs.model_dump(exclude_none=True), "text_sha256": _sha(text).hex(),
                            "source_recommendation_id": body.source_recommendation_id,
                            "expires_at": _iso(body.expires_at)},
                           request.state.request_id)
        rows, receipts = await _load(conn, [mid])
        out = render(rows[0], receipts, now)
        await feed.add(conn, p.org_id, "message_sent",
                       f"{out['from_name'] or 'Dispatch'} to {_names(recipients, out['crew_name'])}: {_clip(text)}",
                       severity="high" if body.priority == "urgent" else "info", user_id=p.user_id,
                       refs={"message_id": mid, **_refs(rows[0])},
                       body={"priority": body.priority, "recipients": len(recipients), "crew_id": body.crew_id})
        for r in recipients:   # the event carries no content; the phone reads its inbox
            await events.emit(conn, p.org_id, "device", "message", user_id=r["id"], high=True)
        await events.emit(conn, p.org_id, "dashboard", "message")
    return JSONResponse(out, status_code=201, headers={"Cache-Control": "no-store"})


# ---- the console -----------------------------------------------------------------------------------


@router.get("/messages", operation_id="listMessages")
async def list_messages(request: Request, p: Principal = Depends(permit("message.read")),
                        to: Annotated[UUID | None, Query()] = None,
                        from_: Annotated[UUID | None, Query(alias="from")] = None,
                        crew_id: Annotated[str | None, Query(pattern=CRW_RE)] = None,
                        ref: Annotated[str | None, Query(pattern=REF_RE)] = None,
                        before: Annotated[str | None, Query(pattern=MSG_RE)] = None,
                        limit: Annotated[int, Query(ge=1, le=200)] = 50):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        now = await _now(conn)
        ids = [r["id"] for r in await (await conn.execute(
            """SELECT m.id FROM app.dispatch_message m
               WHERE (%(to)s::uuid IS NULL OR %(to)s::uuid = ANY (m.to_users))
                 AND (%(from)s::uuid IS NULL OR m.from_user = %(from)s::uuid)
                 AND (%(crew)s::text IS NULL OR m.crew_id = %(crew)s)
                 AND (%(ref)s::text IS NULL OR %(ref)s IN (m.ref_flag_id, m.ref_report_id, m.ref_work_order_id))
                 AND (%(before)s::text IS NULL OR m.id < %(before)s)
               ORDER BY m.id DESC LIMIT %(limit)s""",
            {"to": to, "from": from_, "crew": crew_id, "ref": ref, "before": before, "limit": limit + 1})).fetchall()]
        more = len(ids) > limit
        rows, receipts = await _load(conn, ids[:limit])
    messages = [render(m, receipts, now) for m in rows]
    return JSONResponse({"messages": messages, "next": {"before": messages[-1]["id"]} if more else None},
                        headers={"Cache-Control": "no-store"})


@router.get("/messages/{message_id}", operation_id="getMessage")
async def get_message(message_id: Annotated[str, Path(pattern=MSG_RE)], request: Request,
                      p: Principal = Depends(permit("message.read"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        now = await _now(conn)
        rows, receipts = await _load(conn, [message_id])
    if not rows:
        raise not_found("no such message")
    return JSONResponse(render(rows[0], receipts, now), headers={"Cache-Control": "no-store"})


# ---- the phone -------------------------------------------------------------------------------------


def _inbox_item(m: dict[str, Any], r: dict[str, Any] | None) -> dict[str, Any]:
    return {"id": m["id"], "created_at": _iso(m["created_at"]), "from_name": m["from_name"],
            "crew_name": m["crew_name"], "text": m["text"], "priority": m["priority"], "refs": _refs(m),
            "expires_at": _iso(m["expires_at"]),
            "receipt": None if r is None else {k: v for k, v in _receipt(r).items()
                                               if k not in ("user_id", "display_name", "device_id")}}


@router.get("/devices/{id}/messages", operation_id="listDeviceMessages")
async def device_messages(id: Annotated[str, Path(min_length=1, max_length=64)], request: Request,
                          after: Annotated[str | None, Query(pattern=MSG_RE)] = None,
                          limit: Annotated[int, Query(ge=1, le=100)] = 50,
                          p: Principal = Depends(require(READ)), database: Database = Depends(db)):
    """Messages to this phone's user, oldest first, after `after` (else from the last 24 hours); expired ones
    are left out. `next` is the cursor for the next page, or null when this is the newest."""
    from .devices import own_device_or_404

    async with database.as_principal(p, request.state.request_id) as conn:
        await own_device_or_404(conn, p, id)
        rows = await (await conn.execute(
            f"""{MESSAGE_SQL}
                WHERE %(me)s::uuid = ANY (m.to_users) AND (m.expires_at IS NULL OR m.expires_at > now())
                  AND (CASE WHEN %(after)s::text IS NULL THEN m.created_at > now() - %(back)s
                            ELSE m.id > %(after)s END)
                ORDER BY m.id LIMIT %(limit)s""",
            {"me": p.user_id, "after": after, "back": INBOX_LOOKBACK, "limit": limit + 1})).fetchall()
        more = len(rows) > limit
        rows = rows[:limit]
        receipts = {r["message_id"]: r for r in await (await conn.execute(
            "SELECT r.*, NULL AS display_name FROM app.message_receipt r WHERE r.message_id = ANY(%s) AND r.user_id = %s",
            ([m["id"] for m in rows], p.user_id))).fetchall()}
    items = [_inbox_item(m, receipts.get(m["id"])) for m in rows]
    return JSONResponse({"messages": items, "next": {"after": items[-1]["id"]} if more else None},
                        headers={"Cache-Control": "no-store"})


@router.post("/messages/{message_id}/receipts", operation_id="postMessageReceipt")
async def post_receipt(message_id: Annotated[str, Path(pattern=MSG_RE)], request: Request,
                       p: Principal = Depends(require(READ)), database: Database = Depends(db)):
    from .devices import own_device_or_404
    from .faults import parse
    from .sessions import read_json

    body: ReceiptBody = parse(ReceiptBody, await read_json(request, 8 * 1024))
    async with database.as_principal(p, request.state.request_id) as conn:
        did = await own_device_or_404(conn, p, str(body.device_id))
        cur = await (await conn.execute(
            "SELECT r.*, now() AS now FROM app.message_receipt r WHERE r.message_id = %s AND r.user_id = %s FOR UPDATE",
            (message_id, p.user_id))).fetchone()
        if cur is None:
            raise not_found("no such message for you")
        now = cur["now"]
        for v in (body.delivered_at, body.spoken_at, body.acknowledged_at):
            if v is not None and v > now + FUTURE_SLACK:
                raise ApiError(422, "at_in_future", "a time is more than 5 minutes ahead of the server's clock")
        acked = body.acknowledged_at or cur["acknowledged_at"]
        if body.reply is not None and acked is None:
            raise ApiError(422, "reply_needs_ack", "a reply comes with or after the acknowledgement")
        if body.reply is not None and cur["reply"] is not None and cur["reply"] != body.reply.strip():
            raise ApiError(409, "already_replied", "this message already has your reply")
        new = {
            "delivered_at": cur["delivered_at"] or body.delivered_at or body.spoken_at or body.acknowledged_at,
            "spoken_at": cur["spoken_at"] or body.spoken_at,
            "acknowledged_at": cur["acknowledged_at"] or body.acknowledged_at,
            "ack_via": cur["ack_via"] or (body.ack_via if body.acknowledged_at else None),
            "reply": cur["reply"] or (body.reply.strip() if body.reply else None),
        }
        steps = [s for s in STEPS if cur[f"{s}_at"] is None and new[f"{s}_at"] is not None]
        replied = cur["reply"] is None and new["reply"] is not None
        if steps or replied:
            await conn.execute(
                """UPDATE app.message_receipt SET delivered_at = %(delivered_at)s, spoken_at = %(spoken_at)s,
                          acknowledged_at = %(acknowledged_at)s, ack_via = %(ack_via)s, reply = %(reply)s,
                          device_id = %(device)s, updated_at = now()
                   WHERE message_id = %(mid)s AND user_id = %(me)s""",
                {**new, "device": did, "mid": message_id, "me": p.user_id})
            msg = (await _load(conn, [message_id]))[0][0]
            name = await feed._name(conn, p.user_id)
            for s in steps:
                await audit.record(conn, p.org_id, str(p.user_id), f"message.{s}", message_id,
                                   {"at": _iso(new[f"{s}_at"]), "device_id": str(did),
                                    **({"via": new["ack_via"]} if s == "acknowledged" else {})},
                                   request.state.request_id)
            if replied:
                await audit.record(conn, p.org_id, str(p.user_id), "message.replied", message_id,
                                   {"reply_sha256": _sha(new["reply"]).hex(), "device_id": str(did)},
                                   request.state.request_id)
            for s in steps:
                text = {"delivered": "received", "spoken": "heard", "acknowledged": "acknowledged"}[s]
                headline = f"{name} {text}: {_clip(msg['text'], 80)}"
                if s == "acknowledged" and new["reply"]:
                    headline = f"{name} replied: {_clip(new['reply'])}"
                await feed.add(conn, p.org_id, f"message_{s}", headline, severity="info", user_id=p.user_id,
                               refs={"message_id": message_id, **_refs(msg)},
                               body={"via": new["ack_via"]} if s == "acknowledged" else {})
            if replied and "acknowledged" not in steps:
                await feed.add(conn, p.org_id, "message_acknowledged", f"{name} replied: {_clip(new['reply'])}",
                               severity="info", user_id=p.user_id, refs={"message_id": message_id, **_refs(msg)},
                               body={"via": new["ack_via"], "reply": True})
            await events.emit(conn, p.org_id, "dashboard", "message")
        row = await (await conn.execute(
            "SELECT r.*, NULL AS display_name FROM app.message_receipt r WHERE r.message_id = %s AND r.user_id = %s",
            (message_id, p.user_id))).fetchone()
    out = {k: v for k, v in _receipt(row).items() if k not in ("user_id", "display_name", "device_id")}
    return JSONResponse({"message_id": message_id, "applied": bool(steps or replied), "receipt": out},
                        headers={"Cache-Control": "no-store"})
