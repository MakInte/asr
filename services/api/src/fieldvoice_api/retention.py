"""Retention and legal hold (plan 5.5, SRV-SEC-7, 11 §7.7).

Rules, per org and data type (`app.retention_rule`; with no rule `DEFAULT_DAYS` applies: audio 90 days,
11 §7.1, everything else kept):

* `audio`: a chunk's object (fv-audio) once it was received `days` ago. The `audio_chunk` row stays, with
  its SHA-256 and `deleted_at`, so receipts and the audit chain still say what was stored.
* `photo`: the photo's file, by upload time. The row, hash and signed manifest stay (`content_deleted_at`).
  Its machine-made caption (T7.28) describes what the file showed, so it goes too, with the feed items that
  quote it.
* `transcript`: every copy of what was said. Machine transcripts, their corrections and vectors go as rows,
  the phone's draft as its object; the copy in the stored result and the scouter's checked words are emptied,
  since those rows also say how the session ended and who checked it. A report's own text is the record and
  stays, with its revisions.
* `trail`: device trail points, as rows, by their UTC time; the scouter state history (Rscribe T7.11), which
  holds positions too, by the time of each change; and the live feed's scouter-state items (T7.14), by theirs.

A legal hold (`app.legal_hold`) on the org, a user, a session or a work order keeps everything under it
until an admin releases it: a work order holds its flags' reports' sessions and its flags' photos; a user
their sessions, photos and devices' trail; a session its audio, transcript, photos and its device's trail
from an hour before to an hour after it. Holds are database rows: the audio bucket has no Object Lock, so
there is no S3 legal hold to mirror them to; the deletion job is the only thing that deletes by age.

Deletion is verified: an object is counted deleted only once the store says it is gone (`exists`), rows once
a re-count finds none of them. What couldn't be deleted is counted `failed` and tried again next run.
Retention never touches the evidence bucket, whose Object Lock no one can shorten (store.py).

Each run writes a deletion receipt (`app.retention_run`, append-only): cutoff, counts, and the SHA-256 of
the sorted list of what was deleted (keys and content hashes; the list itself for objects), and a
`retention.deleted` audit event with the same numbers. Setting a rule or a hold needs an admin who signed in
within `step_up_max_age_s`, not by a break-glass grant, and is audited.
"""

from __future__ import annotations

import hashlib
import secrets
from datetime import UTC, datetime, timedelta
from typing import Annotated, Any, Literal
from uuid import UUID

from fastapi import APIRouter, Depends, Path, Query, Request
from fastapi.responses import JSONResponse
from psycopg.types.json import Jsonb
from pydantic import Field

from . import audit, jobqueue
from .access import permit
from .breakglass import refuse_break_glass
from .db import Principal
from .deps import fresh_sign_in
from .faults import _Closed, parse
from .problems import ApiError, not_found
from .sessions import read_json

router = APIRouter(tags=["access"])

DataType = Literal["audio", "transcript", "photo", "trail"]
DATA_TYPES: tuple[str, ...] = DataType.__args__  # type: ignore[attr-defined]
DEFAULT_DAYS: dict[str, int | None] = {"audio": 90, "transcript": None, "photo": None, "trail": None}
BATCH = 5000            # per run and data type; what is left goes next run (`more`)
RUN_RE = r"^rr_[0-9a-f]{20}$"
HOLD_RE = r"^lh_[0-9a-f]{20}$"

# What active holds keep, as SQL over the current org (RLS), spliced in below. A NULL column (a photo with no
# flag) makes `x IN (...)` NULL, so each use is wrapped in coalesce(..., false); otherwise such a row would be
# neither held nor deleted.
HELD_SESSIONS = """(
  SELECT s.id FROM app.session s WHERE
    EXISTS (SELECT 1 FROM app.legal_hold h WHERE h.released_at IS NULL AND (
              (h.scope = 'session' AND h.subject = s.id) OR (h.scope = 'user' AND h.subject = s.user_id::text)))
    OR s.id IN (SELECT r.session_id FROM app.report r
                JOIN app.hazard_flag f ON f.report_id = r.id
                JOIN app.work_order_flag wf ON wf.flag_id = f.id
                JOIN app.legal_hold h ON h.released_at IS NULL AND h.scope = 'work_order'
                                     AND h.subject = wf.work_order_id))"""
HELD_FLAGS = """(
  SELECT wf.flag_id FROM app.work_order_flag wf JOIN app.legal_hold h
    ON h.released_at IS NULL AND h.scope = 'work_order' AND h.subject = wf.work_order_id
  UNION SELECT f.id FROM app.hazard_flag f JOIN app.report r ON r.id = f.report_id
    WHERE r.session_id IN """ + HELD_SESSIONS + ")"
HELD_USERS = "(SELECT subject FROM app.legal_hold WHERE released_at IS NULL AND scope = 'user')"
ORG_HELD = "EXISTS (SELECT 1 FROM app.legal_hold WHERE released_at IS NULL AND scope = 'org')"

AUDIO = """FROM app.audio_chunk c WHERE c.deleted_at IS NULL AND c.received_at < %(cutoff)s"""
AUDIO_HELD = f"c.session_id IN {HELD_SESSIONS}"
PHOTO = """FROM app.photo ph WHERE ph.content_deleted_at IS NULL AND ph.created_at < %(cutoff)s"""
PHOTO_HELD = (f"(ph.session_id IN {HELD_SESSIONS} OR ph.flag_id IN {HELD_FLAGS} "
              f"OR ph.uploaded_by::text IN {HELD_USERS})")
TRANSCRIPT = "FROM app.session_transcript t WHERE t.created_at < %(cutoff)s"
TRANSCRIPT_HELD = f"t.session_id IN {HELD_SESSIONS}"
CORRECTION = "FROM app.transcript_correction t WHERE t.updated_at < %(cutoff)s"
DRAFT = "FROM app.session_draft t WHERE t.received_at < %(cutoff)s"
RESULT = ("FROM app.session_result t WHERE jsonb_typeof(t.transcript) = 'object' "   # JSON null: it had none
          "AND t.created_at < %(cutoff)s")
CHECKED = ("FROM app.session_verification t WHERE (t.verified_text <> '' OR t.verified_body IS NOT NULL "
           "OR t.word_edits <> '[]') AND coalesce(t.submitted_at, t.created_at) < %(cutoff)s")
TRAIL = "FROM app.device_trail t WHERE t.t_utc < %(cutoff)s"
STATE_EVENTS = "FROM app.scouter_state_event t WHERE t.at < %(cutoff)s"
STATE_EVENTS_HELD = f"t.user_id::text IN {HELD_USERS}"
#: The live feed's scouter-state items (T7.14) hold a position too; the feed's other items follow their records.
FEED_STATES = "FROM app.feed_item t WHERE t.type = 'scouter_state' AND t.at < %(cutoff)s"
TRAIL_HELD = f"""(EXISTS (SELECT 1 FROM app.device d WHERE d.id = t.device_id AND d.user_id::text IN {HELD_USERS})
  OR EXISTS (SELECT 1 FROM app.session s WHERE s.id IN {HELD_SESSIONS} AND s.device_id = t.device_id
             AND t.t_utc BETWEEN s.t0_utc - interval '1 hour'
                             AND coalesce(s.completed_at, s.finalized_at, s.t0_utc) + interval '1 hour'))"""


def _id(prefix: str) -> str:
    return f"{prefix}_{secrets.token_hex(10)}"


def _iso(v: datetime | None) -> str | None:
    return v.isoformat() if v else None


async def rules(conn) -> dict[str, dict[str, Any]]:
    """Each data type's days (None: kept), and whether a rule or the default says so."""
    rows = {r["data_type"]: r for r in await (await conn.execute(
        "SELECT data_type, days, updated_by, updated_at FROM app.retention_rule")).fetchall()}
    out = {}
    for t in DATA_TYPES:
        r = rows.get(t)
        out[t] = ({"data_type": t, "days": r["days"], "source": "rule", "updated_by": str(r["updated_by"]),
                   "updated_at": _iso(r["updated_at"])} if r else
                  {"data_type": t, "days": DEFAULT_DAYS[t], "source": "default", "updated_by": None,
                   "updated_at": None})
    return out


async def _count(conn, sql: str, params: dict) -> int:
    return (await (await conn.execute(f"SELECT count(*) AS n {sql}", params)).fetchone())["n"]


async def _gone(store, key: str) -> bool:
    """Deletes an object, and says whether the store no longer has it."""
    try:
        await store.delete(key)
        return not await store.exists(key)
    except Exception:  # noqa: BLE001  # a refused delete (a lock) or a store error: kept, tried next run
        return False


async def _objects(conn, store, kind: str, params: dict, org_held: bool) -> tuple[list[str], int, int, bool, list]:
    """Audio chunks or photo files: delete each object, check it is gone, then mark the row."""
    base, held_sql = (AUDIO, AUDIO_HELD) if kind == "audio" else (PHOTO, PHOTO_HELD)
    if org_held:
        return [], await _count(conn, base, params), 0, False, []
    held = await _count(conn, f"{base} AND coalesce({held_sql}, false)", params)
    if kind == "audio":
        rows = await (await conn.execute(
            f"SELECT c.session_id, c.seq, c.object_key, c.sha256 {base} AND NOT coalesce({held_sql}, false) "
            "ORDER BY c.received_at LIMIT %(limit)s FOR UPDATE OF c SKIP LOCKED", params)).fetchall()
    else:
        rows = await (await conn.execute(
            f"SELECT ph.id, ph.object_key, ph.sha256 {base} AND NOT coalesce({held_sql}, false) "
            "ORDER BY ph.created_at LIMIT %(limit)s FOR UPDATE OF ph SKIP LOCKED", params)).fetchall()
    lines, items, failed = [], [], 0
    for r in rows:
        if not await _gone(store, r["object_key"]):
            failed += 1
            continue
        digest = bytes(r["sha256"]).hex()
        if kind == "audio":
            await conn.execute("UPDATE app.audio_chunk SET deleted_at = now() WHERE session_id = %s AND seq = %s",
                               (r["session_id"], r["seq"]))
            subject = f"{r['session_id']}/{r['seq']}"
        else:
            await conn.execute("UPDATE app.photo SET content_deleted_at = now() WHERE id = %s", (r["id"],))
            await conn.execute("DELETE FROM app.photo_caption WHERE photo_id = %s", (r["id"],))   # T7.28
            await conn.execute("DELETE FROM app.feed_item WHERE type = 'photo_captioned' AND refs->>'photo_id' = %s",
                               (r["id"],))
            subject = r["id"]
        lines.append(f"{kind} {subject} {r['object_key']} {digest}")
        items.append({"subject": subject, "object_key": r["object_key"], "sha256": digest})
    return lines, held, failed, len(rows) == params["limit"], items


async def _drafts(conn, store, params: dict, org_held: bool) -> tuple[list[str], int, int, bool]:
    """The phones' draft transcripts: each object, then its row once the object is gone."""
    if org_held:
        return [], await _count(conn, DRAFT, params), 0, False
    held = await _count(conn, f"{DRAFT} AND coalesce({TRANSCRIPT_HELD}, false)", params)
    rows = await (await conn.execute(
        f"SELECT t.session_id, t.object_key, t.sha256 {DRAFT} AND NOT coalesce({TRANSCRIPT_HELD}, false) "
        "ORDER BY t.received_at LIMIT %(limit)s FOR UPDATE OF t SKIP LOCKED", params)).fetchall()
    lines = []
    for r in rows:
        if await _gone(store, r["object_key"]):
            await conn.execute("DELETE FROM app.session_draft WHERE session_id = %s", (r["session_id"],))
            lines.append(f"draft {r['session_id']} {r['object_key']} {bytes(r['sha256']).hex()}")
    return lines, held, len(rows) - len(lines), len(rows) == params["limit"]


async def _rows(conn, kind: str, params: dict, org_held: bool) -> tuple[list[str], int, int, bool, list]:
    """Transcripts or trail points: delete the rows (or empty the words in them), then check none is left."""
    empty = {"app.session_result": "transcript = NULL",
             "app.session_verification": "verified_text = '', verified_body = NULL, word_edits = '[]'"}
    if kind == "transcript":
        parts = [("transcript", TRANSCRIPT, "app.session_transcript", "t.session_id, t.engine",
                  "t.session_id || ' ' || t.engine || ' ' || encode(sha256(convert_to(t.text, 'UTF8')), 'hex')",
                  TRANSCRIPT_HELD),
                 ("correction", CORRECTION, "app.transcript_correction", "t.session_id, t.engine",
                  "t.session_id || ' ' || t.engine || ' ' || encode(sha256(convert_to(t.corrected, 'UTF8')), 'hex')",
                  TRANSCRIPT_HELD),
                 ("result", RESULT, "app.session_result", "t.session_id",
                  "t.session_id || ' ' || encode(sha256(convert_to(t.transcript::text, 'UTF8')), 'hex')", TRANSCRIPT_HELD),
                 ("checked", CHECKED, "app.session_verification", "t.session_id",
                  "t.session_id || ' ' || encode(sha256(convert_to(coalesce(t.verified_text, ''), 'UTF8')), 'hex')",
                  TRANSCRIPT_HELD)]
    else:
        parts = [("trail", TRAIL, "app.device_trail", "t.device_id, t.boot, t.t_mono_ns",
                  "t.device_id::text || ' ' || t.boot || ' ' || t.t_mono_ns", TRAIL_HELD),
                 ("scouter_state", STATE_EVENTS, "app.scouter_state_event", "t.id",
                  "t.user_id::text || ' ' || t.id", STATE_EVENTS_HELD),
                 ("feed_state", FEED_STATES, "app.feed_item", "t.seq",
                  "coalesce(t.user_id::text, '-') || ' ' || t.seq", STATE_EVENTS_HELD)]
    lines, held, failed, more = [], 0, 0, False
    for label, base, table, key, line, held_sql in parts:
        if org_held:
            held += await _count(conn, base, params)
            continue
        held += await _count(conn, f"{base} AND coalesce({held_sql}, false)", params)
        doomed = await (await conn.execute(
            f"SELECT t.ctid AS tid, {line} AS line {base} AND NOT coalesce({held_sql}, false) "
            "LIMIT %(limit)s FOR UPDATE OF t SKIP LOCKED", params)).fetchall()
        if not doomed:
            continue
        more = more or len(doomed) == params["limit"]
        tids = [d["tid"] for d in doomed]
        act = f"UPDATE {table} t SET {empty[table]}" if table in empty else f"DELETE FROM {table} t"
        gone = await (await conn.execute(f"{act} WHERE t.ctid = ANY(%s::tid[]) RETURNING {key}",
                                         (tids,))).fetchall()
        left = await (await conn.execute(f"SELECT count(*) AS n FROM {table} t WHERE t.ctid = ANY(%s::tid[])",
                                         (tids,))).fetchone()
        failed += len(doomed) - len(gone) + left["n"]
        if label == "transcript":        # its vector comes from its words (embed.py)
            await conn.execute("DELETE FROM app.text_embedding WHERE owner_kind = 'transcript' AND owner_id = ANY(%s)",
                               ([g["session_id"] for g in gone],))
        lines += [f"{label} {d['line']}" for d in doomed]
    return lines, held, failed, more, []


async def run_type(conn, store, org_id: UUID | str, data_type: str, days: int, now: datetime | None = None,
                   limit: int = BATCH) -> dict[str, Any]:
    """One data type's deletion for the current org, and its receipt."""
    started = datetime.now(UTC)
    cutoff = (now or started) - timedelta(days=days)
    params = {"cutoff": cutoff, "limit": limit}
    org_held = (await (await conn.execute(f"SELECT {ORG_HELD} AS held")).fetchone())["held"]
    if data_type in ("audio", "photo"):
        lines, held, failed, more, items = await _objects(conn, store, data_type, params, org_held)
    else:
        lines, held, failed, more, items = await _rows(conn, data_type, params, org_held)
        if data_type == "transcript":
            drafts = await _drafts(conn, store, params, org_held)
            lines, held, failed, more = lines + drafts[0], held + drafts[1], failed + drafts[2], more or drafts[3]
    digest = hashlib.sha256("\n".join(sorted(lines)).encode()).digest()
    receipt = {"id": _id("rr"), "data_type": data_type, "days": days, "cutoff": cutoff, "started_at": started,
               "finished_at": datetime.now(UTC), "deleted": len(lines), "held": held, "failed": failed,
               "more": more, "items_sha256": digest, "verified": failed == 0,
               "detail": {"org_hold": org_held, "items": items}}
    await conn.execute(
        """INSERT INTO app.retention_run (org_id, id, data_type, days, cutoff, started_at, finished_at, deleted,
                                          held, failed, more, items_sha256, verified, detail)
           VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)""",
        (str(org_id), receipt["id"], data_type, days, cutoff, started, receipt["finished_at"], len(lines), held,
         failed, more, digest, failed == 0, Jsonb(receipt["detail"])))
    await audit.record(conn, UUID(str(org_id)), "system", "retention.deleted", receipt["id"],
                       {"data_type": data_type, "days": days, "cutoff": cutoff.isoformat(), "deleted": len(lines),
                        "held": held, "failed": failed, "items_sha256": digest.hex(), "org_hold": org_held})
    return receipt


async def run_org(db, store, org_id: UUID | str, now: datetime | None = None,
                  limit: int = BATCH) -> list[dict[str, Any]]:
    """Every data type with a retention period, each in its own transaction."""
    async with db.tx(org_id) as conn:
        periods = {t: r["days"] for t, r in (await rules(conn)).items() if r["days"] is not None}
    out = []
    for t, days in periods.items():
        async with db.tx(org_id) as conn:
            out.append(await run_type(conn, store, org_id, t, days, now, limit))
    return out


@jobqueue.tasks.periodic(cron="30 2 * * *", periodic_id="retention_daily")
@jobqueue.tasks.task(name="retention_daily", queue="maint")
async def retention_daily(timestamp: int) -> None:
    from .anchoring import _fan_out

    await _fan_out("fv:retention", lambda o: {"org_id": o}, lambda o: f"retention:{o}:{timestamp}")


@jobqueue.tasks.task(name="retention", queue="maint")
async def retention(org_id: str) -> None:
    from . import digestdraft

    res = jobqueue.resources()
    async with res.db.tx(UUID(org_id)) as conn:
        await digestdraft.forget_old(conn, org_id)
    await run_org(res.db, res.store, org_id)


# ---- the API -------------------------------------------------------------------------------------

def render_run(r: dict[str, Any], items: bool = False) -> dict[str, Any]:
    out = {"id": r["id"], "data_type": r["data_type"], "days": r["days"], "cutoff": _iso(r["cutoff"]),
           "started_at": _iso(r["started_at"]), "finished_at": _iso(r["finished_at"]), "deleted": r["deleted"],
           "held": r["held"], "failed": r["failed"], "more": r["more"],
           "items_sha256": bytes(r["items_sha256"]).hex(), "verified": r["verified"],
           "org_hold": bool(r["detail"].get("org_hold"))}
    if items:
        out["items"] = r["detail"].get("items", [])
    return out


def render_hold(h: dict[str, Any]) -> dict[str, Any]:
    return {"id": h["id"], "scope": h["scope"], "subject": h["subject"], "reason": h["reason"],
            "set_by": str(h["set_by"]), "set_at": _iso(h["set_at"]),
            "released_by": str(h["released_by"]) if h["released_by"] else None,
            "released_at": _iso(h["released_at"]), "release_reason": h["release_reason"],
            "active": h["released_at"] is None}


class RuleBody(_Closed):
    days: Annotated[int | None, Field(ge=1, le=36500)]


class HoldBody(_Closed):
    scope: Literal["org", "user", "session", "work_order"]
    subject: Annotated[str | None, Field(min_length=1, max_length=64)] = None
    reason: Annotated[str, Field(min_length=3, max_length=2000)]


class ReleaseBody(_Closed):
    reason: Annotated[str, Field(min_length=3, max_length=2000)]


@router.get("/retention", operation_id="getRetention")
async def get_retention(request: Request, p: Principal = Depends(permit("retention.read"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        current = await rules(conn)
        runs = await (await conn.execute(
            "SELECT * FROM app.retention_run ORDER BY finished_at DESC, id LIMIT 100")).fetchall()
        holds = (await (await conn.execute(
            "SELECT count(*) AS n FROM app.legal_hold WHERE released_at IS NULL")).fetchone())["n"]
    return {"rules": list(current.values()), "runs": [render_run(r) for r in runs], "active_legal_holds": holds}


@router.get("/retention/runs/{run_id}", operation_id="getRetentionRun")
async def get_run(run_id: Annotated[str, Path(pattern=RUN_RE)], request: Request,
                  p: Principal = Depends(permit("retention.read"))):
    """A deletion receipt with its items (for audio and photos: each object's key and SHA-256)."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        r = await (await conn.execute("SELECT * FROM app.retention_run WHERE id = %s", (run_id,))).fetchone()
    if r is None:
        raise not_found("no such retention run")
    return render_run(r, items=True)


@router.put("/retention/{data_type}", operation_id="setRetentionRule")
async def set_rule(data_type: DataType, request: Request, p: Principal = Depends(permit("retention.manage"))):
    refuse_break_glass(p)
    fresh_sign_in(request, p)
    body: RuleBody = parse(RuleBody, await read_json(request, 4 * 1024))
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        was = (await rules(conn))[data_type]["days"]
        await conn.execute(
            """INSERT INTO app.retention_rule (org_id, data_type, days, updated_by) VALUES (%s, %s, %s, %s)
               ON CONFLICT (org_id, data_type) DO UPDATE SET days = excluded.days, updated_by = excluded.updated_by,
                                                             updated_at = now()""",
            (p.org_id, data_type, body.days, p.user_id))
        await audit.record(conn, p.org_id, str(p.user_id), "retention.rule_set", data_type,
                           {"days": body.days, "was": was}, request.state.request_id)
        rule = (await rules(conn))[data_type]
    return rule


async def _subject_exists(conn, scope: str, subject: str | None) -> bool:
    if scope == "org":
        return subject is None
    if subject is None:
        return False
    if scope == "user":
        try:
            UUID(subject)
        except ValueError:
            return False
        sql = "SELECT 1 FROM app.app_user WHERE id = %s::uuid"
    else:
        sql = {"session": "SELECT 1 FROM app.session WHERE id = %s",
               "work_order": "SELECT 1 FROM app.work_order WHERE id = %s"}[scope]
    return await (await conn.execute(sql, (subject,))).fetchone() is not None


@router.get("/legal-holds", operation_id="listLegalHolds")
async def list_holds(request: Request, active: Annotated[bool | None, Query()] = None,
                     p: Principal = Depends(permit("retention.read"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            "SELECT * FROM app.legal_hold WHERE %s::boolean IS NULL OR (released_at IS NULL) = %s "
            "ORDER BY set_at DESC, id LIMIT 1000", (active, active))).fetchall()
    return {"holds": [render_hold(h) for h in rows]}


@router.post("/legal-holds", operation_id="createLegalHold")
async def create_hold(request: Request, p: Principal = Depends(permit("retention.manage"))):
    refuse_break_glass(p)
    fresh_sign_in(request, p)
    body: HoldBody = parse(HoldBody, await read_json(request, 8 * 1024))
    subject = body.subject.lower() if body.scope == "user" and body.subject else body.subject
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        if not await _subject_exists(conn, body.scope, subject):
            if body.scope == "org" or subject is None:
                raise ApiError(400, "invalid_request", "an org hold has no subject; any other hold needs one")
            raise not_found(f"no such {body.scope.replace('_', ' ')}")
        h = await (await conn.execute(
            """INSERT INTO app.legal_hold (org_id, id, scope, subject, reason, set_by)
               VALUES (%s, %s, %s, %s, %s, %s) RETURNING *""",
            (p.org_id, _id("lh"), body.scope, subject, body.reason.strip(), p.user_id))).fetchone()
        await audit.record(conn, p.org_id, str(p.user_id), "legal_hold.set", h["id"],
                           {"scope": body.scope, "subject": subject, "reason": h["reason"]}, request.state.request_id)
    return JSONResponse(render_hold(h), status_code=201)


@router.post("/legal-holds/{hold_id}/release", operation_id="releaseLegalHold")
async def release_hold(hold_id: Annotated[str, Path(pattern=HOLD_RE)], request: Request,
                       p: Principal = Depends(permit("retention.manage"))):
    refuse_break_glass(p)
    fresh_sign_in(request, p)
    body: ReleaseBody = parse(ReleaseBody, await read_json(request, 8 * 1024))
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        h = await (await conn.execute("SELECT * FROM app.legal_hold WHERE id = %s FOR UPDATE",
                                      (hold_id,))).fetchone()
        if h is None:
            raise not_found("no such legal hold")
        if h["released_at"] is not None:
            raise ApiError(409, "released", "this hold was already released")
        h = await (await conn.execute(
            """UPDATE app.legal_hold SET released_by = %s, released_at = now(), release_reason = %s
               WHERE id = %s RETURNING *""", (p.user_id, body.reason.strip(), hold_id))).fetchone()
        await audit.record(conn, p.org_id, str(p.user_id), "legal_hold.released", hold_id,
                           {"scope": h["scope"], "subject": h["subject"], "reason": h["release_reason"]},
                           request.state.request_id)
    return render_hold(h)
