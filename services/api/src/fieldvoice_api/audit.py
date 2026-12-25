"""Tamper-evident audit log (feature list 26): a hash chain per org in `app.audit_event`.

Each event's `hash` is `sha256(prev_hash || JCS(fields))`, where `fields` are the row's org, seq, time
(ISO 8601, microseconds, UTC), actor, action, subject and detail, and `prev_hash` is the previous event's
hash (32 zero bytes before the first). Events are appended under a per-org transaction lock, so the
chain has no forks, and in the same transaction as the change they describe, so a rolled-back change
leaves no event. A refusal (which rolls its transaction back) is recorded in a transaction of its own.

The api role can only insert and read the table, and a trigger refuses UPDATE, DELETE and TRUNCATE for
everyone (migration 0010). Someone with superuser access can still rewrite rows, so `verify` recomputes
the chain and `anchor` copies its head out of the database (object store, with S3 Object Lock when
`FV_AUDIT_LOCK_DAYS` is set); a rewrite then breaks either the chain or its match with an anchor.
"""

from __future__ import annotations

import hashlib
import json
from datetime import UTC, datetime
from typing import Any
from uuid import UUID

from psycopg.types.json import Jsonb

from .digest import jcs

GENESIS = bytes(32)
LOCK_SQL = "SELECT pg_advisory_xact_lock(hashtext('audit:' || %s))"
HEAD_SQL = "SELECT seq, hash FROM app.audit_event WHERE org_id = %s ORDER BY seq DESC LIMIT 1"
INSERT_SQL = """INSERT INTO app.audit_event (org_id, seq, at, actor, action, subject, detail, request_id,
                    prev_hash, hash) VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s)"""


def iso_us(at: datetime) -> str:
    return at.astimezone(UTC).strftime("%Y-%m-%dT%H:%M:%S.%fZ")


def event_hash(prev: bytes, org_id: UUID | str, seq: int, at: datetime, actor: str, action: str, subject: str,
               detail: dict[str, Any]) -> bytes:
    fields = {"org_id": str(org_id), "seq": seq, "at": iso_us(at), "actor": actor, "action": action,
              "subject": subject, "detail": detail}
    return hashlib.sha256(prev + jcs(fields)).digest()


def _row(org_id, head, actor: str, action: str, subject: str, detail: dict[str, Any] | None, request_id: str | None):
    # Round-trip the detail through JSON so what is hashed is exactly what jsonb gives back on verify.
    detail = json.loads(json.dumps(detail or {}, default=str))
    seq = (head["seq"] if head else 0) + 1
    prev = bytes(head["hash"]) if head else GENESIS
    at = datetime.now(UTC)
    h = event_hash(prev, org_id, seq, at, actor, action, subject, detail)
    return (org_id, seq, at, actor, action, subject, Jsonb(detail), request_id, prev, h)


async def record(conn, org_id: UUID, actor: str, action: str, subject: str, detail: dict[str, Any] | None = None,
                 request_id: str | None = None) -> None:
    """Append one event in the caller's transaction (fv_app, tenant context set)."""
    await conn.execute(LOCK_SQL, (str(org_id),))
    cur = await conn.execute(HEAD_SQL, (org_id,))
    head = await cur.fetchone()
    await conn.execute(INSERT_SQL, _row(org_id, _dict(head), actor, action, subject, detail, request_id))


async def record_refusal(database, p, action: str, subject: str, detail: dict[str, Any] | None = None,
                         request_id: str | None = None) -> None:
    """An event about a request that is about to fail: its own transaction, since the request's rolls back."""
    async with database.as_principal(p, request_id or "") as conn:
        await record(conn, p.org_id, str(p.user_id), action, subject, detail, request_id)


def record_sync(conn, org_id: UUID | str, actor: str, action: str, subject: str,
                detail: dict[str, Any] | None = None) -> None:
    """The same for `fieldvoice-admin` (psycopg sync, fv_owner)."""
    conn.execute(LOCK_SQL, (str(org_id),))
    head = conn.execute(HEAD_SQL, (org_id,)).fetchone()
    conn.execute(INSERT_SQL, _row(org_id, _dict(head), actor, action, subject, detail, None))


def _dict(head):
    if head is None or isinstance(head, dict):
        return head
    return {"seq": head[0], "hash": head[1]}


def verify_rows(org_id: UUID | str, rows) -> tuple[int, str | None]:
    """Recompute a chain from its rows in seq order: (events checked, first problem or None)."""
    prev, n = GENESIS, 0
    for r in rows:
        n += 1
        if r["seq"] != n:
            return n, f"event {n} is missing (next is {r['seq']})"
        if bytes(r["prev_hash"]) != prev:
            return n, f"event {n}: prev_hash is not event {n - 1}'s hash"
        h = event_hash(prev, org_id, r["seq"], r["at"], r["actor"], r["action"], r["subject"], r["detail"])
        if h != bytes(r["hash"]):
            return n, f"event {n} was changed after it was written"
        prev = h
    return n, None
