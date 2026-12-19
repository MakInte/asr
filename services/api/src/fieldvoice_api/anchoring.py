"""Local audit anchoring (plan 5.4, SRV-SEC-5, T6.46): checkpoints, daily anchor files, SIEM export.

**Checkpoints.** Every 15 minutes, for each org whose audit chain grew, `checkpoint` writes a row with the
chain head (seq and hash), the Merkle root (RFC 6962) of the event hashes since the last checkpoint, and
the previous checkpoint's hash. Its own hash is sha-256 of the JCS form of those fields, and the local TSA
(`tsa.py`) time-stamps that hash. A rewrite of a past event then has to change the chain (which `verify`
finds), or re-hash the chain after it, which no longer matches the checkpoints' heads and roots.

**Daily anchor file.** `daily_anchor` puts a day's checkpoints (with their tokens and the TSA certificate)
in one JSON document signed as a JWS (`fv-audit-anchor+jws`) by the org's receipt key, keeps it in the
database and the evidence bucket (Object Lock when `FV_AUDIT_LOCK_DAYS` is set), and mails it to the
records officer through the utility's own SMTP relay when `FV_SMTP_HOST` and `FV_ANCHOR_MAIL_TO` are set.
Kept outside the appliance, the files are what a rewrite with database superuser access can't reach.
`tools/birdseye-verify.py audit` checks an event export against them without the appliance.

**SIEM.** `GET /audit/events` exports events as JSON lines or RFC 5424 syslog; with `FV_SIEM_SYSLOG` set
(`tcp://host:port` or `udp://host:port`, on the utility's network), `siem_push` sends new events every
minute and remembers how far it got per org (`app.siem_cursor`), so a failed send is retried, not lost.
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import logging
import smtplib
import socket
from datetime import UTC, date, datetime, timedelta
from email.message import EmailMessage
from typing import Any
from urllib.parse import urlsplit
from uuid import UUID

from . import audit, jobqueue
from . import tsa as tsa_mod
from .digest import jcs
from .signing import ReceiptKeys, sign_jws

log = logging.getLogger(__name__)

ANCHOR_TYP = "fv-audit-anchor+jws"
ANCHOR_TYPE = "birdseye-audit-anchor"
GENESIS = bytes(32)
LOCK_SQL = "SELECT pg_advisory_xact_lock(hashtext('checkpoint:' || %s))"
CHECKPOINT_COLUMNS = "seq, first_seq, last_seq, head_hash, merkle_root, prev_hash, hash, at, tst"


# ---- Merkle tree (RFC 6962 §2.1) ---------------------------------------------------------------------


def leaf_hash(h: bytes) -> bytes:
    return hashlib.sha256(b"\x00" + h).digest()


def node_hash(left: bytes, right: bytes) -> bytes:
    return hashlib.sha256(b"\x01" + left + right).digest()


def _split(n: int) -> int:
    """The largest power of two smaller than n (n >= 2)."""
    k = 1
    while k * 2 < n:
        k *= 2
    return k


def merkle_root(hashes: list[bytes]) -> bytes:
    """MTH over the event hashes as leaves; sha-256 of nothing for none."""
    if not hashes:
        return hashlib.sha256(b"").digest()
    level = [leaf_hash(h) for h in hashes]

    def mth(lo: int, hi: int) -> bytes:
        if hi - lo == 1:
            return level[lo]
        k = _split(hi - lo)
        return node_hash(mth(lo, lo + k), mth(lo + k, hi))

    return mth(0, len(level))


def inclusion_proof(index: int, hashes: list[bytes]) -> list[bytes]:
    """The audit path (RFC 6962 §2.1.1) of leaf [index]: what proves one event is under a checkpoint's root
    without the other events (an evidence pack carries this, plan 5.3)."""
    if not 0 <= index < len(hashes):
        raise IndexError("no such leaf")

    def path(m: int, d: list[bytes]) -> list[bytes]:
        if len(d) == 1:
            return []
        k = _split(len(d))
        if m < k:
            return path(m, d[:k]) + [merkle_root(d[k:])]
        return path(m - k, d[k:]) + [merkle_root(d[:k])]

    return path(index, hashes)


def root_from_proof(h: bytes, index: int, size: int, proof: list[bytes]) -> bytes:
    """The root that leaf [h] at [index] of [size] leaves and its audit path give (RFC 9162 §2.1.3.2)."""
    if not 0 <= index < size:
        raise ValueError("index out of range")
    fn, sn, r = index, size - 1, leaf_hash(h)
    for p in proof:
        if sn == 0:
            raise ValueError("proof too long")
        if fn & 1 or fn == sn:
            r = node_hash(p, r)
            while not fn & 1 and fn:
                fn, sn = fn >> 1, sn >> 1
        else:
            r = node_hash(r, p)
        fn, sn = fn >> 1, sn >> 1
    if sn != 0:
        raise ValueError("proof too short")
    return r


# ---- checkpoints -------------------------------------------------------------------------------------


def checkpoint_fields(org_id, seq: int, first_seq: int, last_seq: int, head_hash: bytes, root: bytes,
                      prev_hash: bytes, at: datetime) -> dict[str, Any]:
    return {"org_id": str(org_id), "seq": seq, "first_seq": first_seq, "last_seq": last_seq,
            "head_hash": head_hash.hex(), "merkle_root": root.hex(), "prev_hash": prev_hash.hex(),
            "at": audit.iso_us(at)}


def checkpoint_hash(fields: dict[str, Any]) -> bytes:
    return hashlib.sha256(jcs(fields)).digest()


def checkpoint_json(org_id, row) -> dict[str, Any]:
    """A checkpoint as the API and the anchor files give it: its hashed fields, its hash and its token."""
    out = checkpoint_fields(org_id, row["seq"], row["first_seq"], row["last_seq"], bytes(row["head_hash"]),
                            bytes(row["merkle_root"]), bytes(row["prev_hash"]), row["at"])
    out["hash"] = bytes(row["hash"]).hex()
    out["tst"] = base64.b64encode(bytes(row["tst"])).decode() if row["tst"] is not None else None
    return out


async def checkpoint(conn, org_id: UUID | str, tsa: tsa_mod.TimeStampAuthority | None,
                     at: datetime | None = None) -> dict[str, Any] | None:
    """A checkpoint of the org's chain since the last one, in the caller's transaction (fv_app, org context
    set); None when no event was added since."""
    await conn.execute(LOCK_SQL, (str(org_id),))
    last = await (await conn.execute(
        f"SELECT {CHECKPOINT_COLUMNS} FROM app.audit_checkpoint WHERE org_id = %s ORDER BY seq DESC LIMIT 1",
        (org_id,))).fetchone()
    head = await (await conn.execute(audit.HEAD_SQL, (org_id,))).fetchone()
    if head is None or (last is not None and head["seq"] <= last["last_seq"]):
        return None
    first = last["last_seq"] + 1 if last else 1
    rows = await (await conn.execute(
        "SELECT seq, hash FROM app.audit_event WHERE org_id = %s AND seq BETWEEN %s AND %s ORDER BY seq",
        (org_id, first, head["seq"]))).fetchall()
    if len(rows) != head["seq"] - first + 1:
        raise RuntimeError(f"audit chain of org {org_id} has gaps between {first} and {head['seq']}")
    seq = last["seq"] + 1 if last else 1
    prev = bytes(last["hash"]) if last else GENESIS
    at = at or datetime.now(UTC)
    root = merkle_root([bytes(r["hash"]) for r in rows])
    h = checkpoint_hash(checkpoint_fields(org_id, seq, first, head["seq"], bytes(head["hash"]), root, prev, at))
    token = tsa.stamp(h, at=at) if tsa else None
    row = await (await conn.execute(
        f"""INSERT INTO app.audit_checkpoint (org_id, seq, first_seq, last_seq, head_hash, merkle_root, prev_hash,
                                              hash, at, tst)
            VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s) RETURNING {CHECKPOINT_COLUMNS}""",
        (org_id, seq, first, head["seq"], bytes(head["hash"]), root, prev, h, at, token))).fetchone()
    return checkpoint_json(org_id, row)


def check_checkpoints(org_id, hashes: dict[int, bytes], checkpoints: list[dict[str, Any]],
                      cert_der: bytes | None = None) -> list[str]:
    """Problems between a chain (seq → event hash) and checkpoints (as `checkpoint_json` gives them, in seq
    order): a checkpoint's own hash, its link to the one before, its head and root against the chain, and
    with [cert_der] its time-stamp token. Shared by `fieldvoice-admin audit-verify` and the tests; the
    stand-alone verifier has its own copy."""
    problems: list[str] = []
    prev: dict[str, Any] | None = None
    for c in checkpoints:
        n = c["seq"]
        fields = {k: c[k] for k in ("org_id", "seq", "first_seq", "last_seq", "head_hash", "merkle_root",
                                    "prev_hash", "at")}
        if fields["org_id"] != str(org_id):
            problems.append(f"checkpoint {n} names another org")
            continue
        h = checkpoint_hash(fields)
        if h.hex() != c["hash"]:
            problems.append(f"checkpoint {n} was changed after it was made")
        if prev is not None and prev["seq"] + 1 == n and (
                c["prev_hash"] != prev["hash"] or c["first_seq"] != prev["last_seq"] + 1):
            problems.append(f"checkpoint {n} does not follow checkpoint {prev['seq']}")
        if prev is None and n == 1 and (c["prev_hash"] != GENESIS.hex() or c["first_seq"] != 1):
            problems.append("checkpoint 1 does not start the chain")
        span = range(c["first_seq"], c["last_seq"] + 1)
        if any(s not in hashes for s in span):
            problems.append(f"checkpoint {n}: the chain no longer has events {c['first_seq']}..{c['last_seq']}")
        elif hashes[c["last_seq"]].hex() != c["head_hash"]:
            problems.append(f"checkpoint {n}: the chain's hash at event {c['last_seq']} differs (events were "
                            "rewritten)")
        elif merkle_root([hashes[s] for s in span]).hex() != c["merkle_root"]:
            problems.append(f"checkpoint {n}: the Merkle root of events {c['first_seq']}..{c['last_seq']} "
                            "differs (events were rewritten)")
        if cert_der is not None:
            if c.get("tst") is None:
                problems.append(f"checkpoint {n} has no time-stamp")
            else:
                try:
                    tsa_mod.verify(base64.b64decode(c["tst"]), h, cert_der)
                except tsa_mod.TokenError as e:
                    problems.append(f"checkpoint {n}: time-stamp: {e}")
        prev = c
    return problems


# ---- daily anchor files ------------------------------------------------------------------------------


def day_bounds(day: date) -> tuple[datetime, datetime]:
    start = datetime(day.year, day.month, day.day, tzinfo=UTC)
    return start, start + timedelta(days=1)


async def daily_anchor(conn, org_id: UUID | str, day: date, keys: ReceiptKeys,
                       tsa: tsa_mod.TimeStampAuthority | None) -> tuple[str, bool]:
    """The org's signed anchor file for [day] (UTC): (JWS, made now). Made once; later calls return it."""
    org = str(org_id)
    old = await (await conn.execute("SELECT jws FROM app.audit_anchor_file WHERE org_id = %s AND day = %s",
                                    (org, day))).fetchone()
    if old is not None:
        return old["jws"], False
    start, end = day_bounds(day)
    rows = await (await conn.execute(
        f"""SELECT {CHECKPOINT_COLUMNS} FROM app.audit_checkpoint WHERE org_id = %s AND at >= %s AND at < %s
            ORDER BY seq""", (org, start, end))).fetchall()
    before = await (await conn.execute(
        "SELECT seq, hash FROM app.audit_checkpoint WHERE org_id = %s AND at < %s ORDER BY seq DESC LIMIT 1",
        (org, start))).fetchone()
    key = await keys.current(conn, org)
    payload = {
        "type": ANCHOR_TYPE, "version": 1, "org_id": org, "day": day.isoformat(),
        "made_at": audit.iso_us(datetime.now(UTC)),
        # the last checkpoint of an earlier day, so consecutive files link up even across quiet days
        "previous": {"seq": before["seq"], "hash": bytes(before["hash"]).hex()} if before else None,
        "checkpoints": [checkpoint_json(org, r) for r in rows],
        "tsa_certificate": base64.b64encode(tsa.cert_der).decode() if tsa else None,
    }
    jws = sign_jws(key.private, {"typ": ANCHOR_TYP, "kid": key.kid, "jwk": key.jwk}, jcs(payload))
    await conn.execute("INSERT INTO app.audit_anchor_file (org_id, day, jws, checkpoints) VALUES (%s, %s, %s, %s)",
                       (org, day, jws, len(rows)))
    await audit.record(conn, org, "system", "audit.anchor_made", day.isoformat(),
                       {"checkpoints": len(rows), "kid": key.kid})
    return jws, True


def anchor_key(org_id, day: date) -> str:
    return f"audit-anchors/{org_id}/daily/{day.isoformat()}.jws"


async def keep(store, org_id, day: date, jws: str, lock_days: int | None) -> None:
    """A copy in the evidence bucket, under Object Lock when configured."""
    if lock_days:
        await store.put_locked(anchor_key(org_id, day), jws.encode(), "application/jose", lock_days)
    else:
        await store.put(anchor_key(org_id, day), jws.encode(), "application/jose")


def mail(settings, org_id, day: date, jws: str, smtp=None) -> bool:
    """Sends the file to the records officer through the utility's SMTP relay; False when not configured."""
    host, to = getattr(settings, "smtp_host", None), getattr(settings, "anchor_mail_to", None)
    if not host or not to:
        return False
    msg = EmailMessage()
    msg["Subject"] = f"Birdseye audit anchor {day.isoformat()} (org {org_id})"
    msg["From"] = settings.smtp_from
    msg["To"] = to
    msg.set_content(
        f"The signed audit anchor file for {day.isoformat()} (UTC) is attached. Keep it outside the Birdseye\n"
        "appliance. To check the audit log against it:\n\n"
        "  birdseye-verify.py audit --events EVENTS.jsonl --anchor FILE.jws\n")
    msg.add_attachment(jws.encode(), maintype="application", subtype="jose",
                       filename=f"audit-anchor-{org_id}-{day.isoformat()}.jws")
    with (smtp or smtplib.SMTP)(host, settings.smtp_port, timeout=30) as s:
        s.send_message(msg)
    return True


# ---- SIEM: JSON lines and syslog ---------------------------------------------------------------------


def event_json(row) -> dict[str, Any]:
    return {"org_id": str(row["org_id"]), "seq": row["seq"], "at": audit.iso_us(row["at"]), "actor": row["actor"],
            "action": row["action"], "subject": row["subject"], "detail": row["detail"],
            "request_id": row["request_id"], "prev_hash": bytes(row["prev_hash"]).hex(),
            "hash": bytes(row["hash"]).hex()}


def jsonl(row) -> str:
    return json.dumps(event_json(row), separators=(",", ":"), ensure_ascii=False)


def _msgid(action: str) -> str:
    out = "".join(c if 33 <= ord(c) <= 126 else "_" for c in action)[:32]
    return out or "-"


def syslog(row, hostname: str) -> str:
    """RFC 5424: facility log audit (13), severity informational (6); the event as JSON in MSG."""
    host = "".join(c for c in hostname if 33 <= ord(c) <= 126)[:255] or "-"
    return f"<110>1 {audit.iso_us(row['at'])} {host} birdseye - {_msgid(row['action'])} - {jsonl(row)}"


def parse_target(target: str) -> tuple[str, str, int]:
    u = urlsplit(target)
    if u.scheme not in ("tcp", "udp") or not u.hostname or not u.port:
        raise ValueError("FV_SIEM_SYSLOG must be tcp://host:port or udp://host:port")
    return u.scheme, u.hostname, u.port


def send_syslog(target: str, lines: list[str]) -> None:
    """TCP with octet-counting framing (RFC 6587 §3.4.1), or one datagram per message over UDP (RFC 5426)."""
    scheme, host, port = parse_target(target)
    if scheme == "tcp":
        with socket.create_connection((host, port), timeout=10) as s:
            for line in lines:
                b = line.encode()
                s.sendall(f"{len(b)} ".encode() + b)
    else:
        with socket.socket(socket.AF_INET6 if ":" in host else socket.AF_INET, socket.SOCK_DGRAM) as s:
            for line in lines:
                s.sendto(line.encode()[:8192], (host, port))


async def siem_push(conn, org_id, target: str, hostname: str, batch: int = 1000) -> int:
    """Sends the org's events after its cursor and moves the cursor, in the caller's transaction: a send
    that fails rolls the cursor back, so the events go again next time (at least once)."""
    await conn.execute("INSERT INTO app.siem_cursor (org_id, last_seq) VALUES (%s, 0) ON CONFLICT DO NOTHING",
                       (org_id,))
    cur = await (await conn.execute("SELECT last_seq FROM app.siem_cursor WHERE org_id = %s FOR UPDATE",
                                    (org_id,))).fetchone()
    rows = await (await conn.execute(
        "SELECT * FROM app.audit_event WHERE org_id = %s AND seq > %s ORDER BY seq LIMIT %s",
        (org_id, cur["last_seq"], batch))).fetchall()
    if not rows:
        return 0
    await asyncio.to_thread(send_syslog, target, [syslog(r, hostname) for r in rows])
    await conn.execute("UPDATE app.siem_cursor SET last_seq = %s, at = now() WHERE org_id = %s",
                       (rows[-1]["seq"], org_id))
    return len(rows)


# ---- jobs (maint queue) ------------------------------------------------------------------------------


async def _orgs(res) -> list[str]:
    async with res.db.tx() as conn:
        return [str(r["id"]) for r in await (await conn.execute("SELECT id FROM app.org_ids()")).fetchall()]


async def _fan_out(task: str, args_of, key_of) -> None:
    res = jobqueue.resources()
    orgs = await _orgs(res)
    async with res.db.tx() as conn:
        for org in orgs:
            await jobqueue.enqueue(conn, task, queue="maint", args=args_of(org), key=key_of(org))


@jobqueue.tasks.periodic(cron="*/15 * * * *", periodic_id="audit_checkpoints")
@jobqueue.tasks.task(name="audit_checkpoints", queue="maint")
async def audit_checkpoints(timestamp: int) -> None:
    await _fan_out("fv:audit_checkpoint", lambda o: {"org_id": o}, lambda o: f"checkpoint:{o}:{timestamp}")


@jobqueue.tasks.task(name="audit_checkpoint", queue="maint")
async def audit_checkpoint(org_id: str) -> None:
    res = jobqueue.resources()
    async with res.db.tx(org_id) as conn:
        await checkpoint(conn, org_id, tsa_mod.from_settings(res.settings))


@jobqueue.tasks.periodic(cron="15 0 * * *", periodic_id="audit_anchors_daily")
@jobqueue.tasks.task(name="audit_anchors_daily", queue="maint")
async def audit_anchors_daily(timestamp: int) -> None:
    """Yesterday's file for every org, a quarter hour after midnight UTC (after the midnight checkpoint)."""
    day = (datetime.fromtimestamp(timestamp, UTC) - timedelta(days=1)).date().isoformat()
    await _fan_out("fv:audit_anchor_day", lambda o: {"org_id": o, "day": day}, lambda o: f"anchor:{o}:{day}")


@jobqueue.tasks.task(name="audit_anchor_day", queue="maint")
async def audit_anchor_day(org_id: str, day: str, evidence=None) -> None:
    res = jobqueue.resources()
    settings = res.settings
    if not getattr(settings, "receipt_key_secret", None):
        log.error("FV_RECEIPT_KEY_SECRET is not set: no audit anchor file for %s", day)
        return
    d = date.fromisoformat(day)
    async with res.db.tx(org_id) as conn:
        jws, made = await daily_anchor(conn, org_id, d, ReceiptKeys(settings.receipt_key_secret),
                                       tsa_mod.from_settings(settings))
    if not made:
        return
    if evidence is None:
        from .main import make_store

        evidence = make_store(settings, evidence=True)
    await keep(evidence, org_id, d, jws, settings.audit_lock_days)
    try:
        sent = await asyncio.to_thread(mail, settings, org_id, d, jws)
    except (OSError, smtplib.SMTPException) as e:
        log.warning("audit anchor %s not mailed: %s", day, e)
        async with res.db.tx(org_id) as conn:
            await audit.record(conn, org_id, "system", "audit.anchor_mail_failed", day, {"error": type(e).__name__})
        return
    if sent:
        async with res.db.tx(org_id) as conn:
            await audit.record(conn, org_id, "system", "audit.anchor_mailed", day, {"to": settings.anchor_mail_to})


@jobqueue.tasks.periodic(cron="* * * * *", periodic_id="siem_push")
@jobqueue.tasks.task(name="siem_push", queue="maint")
async def siem_push_all(timestamp: int) -> None:
    res = jobqueue.resources()
    target = getattr(res.settings, "siem_syslog", None)
    if not target:
        return
    host = res.settings.siem_hostname or socket.gethostname()
    for org in await _orgs(res):
        try:
            async with res.db.tx(org) as conn:
                await siem_push(conn, org, target, host)
        except OSError as e:   # the collector is down: try again next minute
            log.warning("SIEM push for org %s failed: %s", org, e)
            return
