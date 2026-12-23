"""Sessions: open, chunks, event parts, finalize, read, result (09 §2.3, openapi.yaml)."""

from __future__ import annotations

import functools
import hashlib
import json
from datetime import UTC, datetime
from typing import Annotated, Any
from uuid import UUID

import psycopg
from fastapi import APIRouter, Depends, Header, Path, Request, Response
from fastapi.responses import JSONResponse
from fieldvoice_core.session import DraftTranscript, SessionManifest, SessionOpen, dump, open_conflicts, parse_event
from pydantic import BaseModel, ConfigDict, Field, ValidationError

from . import audit, fastpath
from .auth import READ, UPLOAD
from .db import Database, Principal
from .deps import db, require, store
from .digest import jcs, parse_repr_digest, repr_digest
from .hardened import FVE1_MAGIC, DecryptError, StreamingKey, decrypt_fve1, file_aad, info
from .problems import ApiError, not_found
from .push import session_device_token
from .events import emit
from .push import sync as push_sync
from .pipeline.jobs import enqueue_transcribe
from .report_store import create_placeholder, create_stub_result, session_reports, stub_result
from .signing import OrgKey, SignatureError, verify_manifest
from .store import ObjectStore
from .stub import HEADER as STUB_HEADER
from .unwrap import UnwrapUnavailable

router = APIRouter(tags=["sessions"])

ULID_RE = r"^[0-9A-HJKMNP-TV-Z]{26}$"
Sid = Annotated[str, Path(pattern=ULID_RE)]
Seq = Annotated[int, Path(ge=1, le=9999)]
Part = Annotated[int, Path(ge=1, le=9999)]
FLAC_MAGIC = b"fLaC"
FVE1_TYPE = "application/vnd.fieldvoice.fve1"  # a hardened chunk: the phone's FVE1 ciphertext (T5.8)
POLL_AFTER_S = 10
MAX_DRAFT_BYTES = 2 * 1024 * 1024  # 20 000 words (the schema's cap) at ~80 bytes each, with room


# ---- helpers ---------------------------------------------------------------------------------


def validation_errors(e: ValidationError, prefix: str = "") -> list[dict[str, str]]:
    return [{"pointer": prefix + "/" + "/".join(str(p) for p in err["loc"]), "message": err["msg"]}
            for err in e.errors(include_url=False)][:50]


async def read_json(request: Request, limit: int = 256 * 1024) -> Any:
    body = await read_body(request, limit)
    try:
        return json.loads(body, parse_constant=_no_constant)
    except (ValueError, UnicodeDecodeError) as e:
        raise ApiError(400, "invalid_request", f"body is not JSON: {e}") from e


def _no_constant(name: str):
    raise ValueError(f"{name} is not allowed")


async def read_body(request: Request, limit: int) -> bytes:
    """Read at most `limit` bytes; more is a 413 (09 §2.3 step 3)."""
    declared = request.headers.get("content-length")
    if declared and declared.isdigit() and int(declared) > limit:
        raise ApiError(413, "payload_too_large", f"limit is {limit} bytes")
    buf = bytearray()
    async for part in request.stream():
        buf += part
        if len(buf) > limit:
            raise ApiError(413, "payload_too_large", f"limit is {limit} bytes")
    return bytes(buf)


def require_media_type(request: Request, *allowed: str) -> None:
    ct = request.headers.get("content-type", "").split(";", 1)[0].strip().lower()
    if ct not in allowed:
        raise ApiError(415, "unsupported_media_type", f"expected {' or '.join(allowed)}")


def ndjson_lines(body: bytes) -> list[tuple[int, dict[str, Any]]]:
    out = []
    try:
        text = body.decode("utf-8")
    except UnicodeDecodeError as e:
        raise ApiError(400, "invalid_request", "NDJSON must be UTF-8") from e
    for n, line in enumerate(text.splitlines(), start=1):
        if not line.strip():
            continue
        if len(line) > 16 * 1024:
            raise ApiError(422, "schema_invalid_fields", f"line {n} is too long")
        try:
            obj = json.loads(line, parse_constant=_no_constant)
        except ValueError as e:
            raise ApiError(400, "invalid_request", f"line {n} is not JSON") from e
        if not isinstance(obj, dict):
            raise ApiError(422, "schema_invalid_fields", f"line {n} is not an object")
        out.append((n, obj))
    return out


def iso(ts: datetime | None) -> str | None:
    return ts.astimezone(UTC).isoformat().replace("+00:00", "Z") if ts else None


async def load_session(conn: psycopg.AsyncConnection, p: Principal, sid: str, *, own: bool, lock: bool = False):
    """The session if the caller may see it. `own`: only the caller's own (upload routes). RLS adds the org."""
    sql = "SELECT * FROM app.session WHERE id = %s" + (" AND user_id = %s" if own else "")
    sql += " FOR UPDATE" if lock else ""
    row = await (await conn.execute(sql, (sid, p.user_id) if own else (sid,))).fetchone()
    if row is None:
        raise not_found("no such session")
    return row


async def stored_chunks(conn, sid: str) -> dict[int, bytes]:
    rows = await (await conn.execute(
        "SELECT seq, sha256 FROM app.audio_chunk WHERE session_id = %s ORDER BY seq", (sid,))).fetchall()
    return {r["seq"]: bytes(r["sha256"]) for r in rows}


async def stored_encryption(conn, sid: str) -> dict[int, bool]:
    rows = await (await conn.execute(
        "SELECT seq, encrypted FROM app.audio_chunk WHERE session_id = %s", (sid,))).fetchall()
    return {r["seq"]: r["encrypted"] for r in rows}


def hardened(row) -> bool:
    """The sealed manifest declares hardened mode (an `enc` block): every chunk must come encrypted."""
    return row["manifest"] is not None and row["manifest"].get("enc") is not None


async def stored_parts(conn, sid: str) -> set[int]:
    rows = await (await conn.execute("SELECT part FROM app.session_events_part WHERE session_id = %s", (sid,))).fetchall()
    return {r["part"] for r in rows}


def expected_digests(row) -> dict[int, bytes]:
    if row["manifest"] is None:
        return {}
    return {c["seq"]: bytes.fromhex(c["sha256"]) for c in row["manifest"]["audio"]["chunks"]}


def missing_of(row, chunks: dict[int, bytes], parts: set[int]) -> tuple[list[int], list[int]]:
    if row["manifest"] is None:
        return [], []
    return (sorted(set(range(1, row["expected_chunks"] + 1)) - set(chunks)),
            sorted(set(range(1, row["events_parts"] + 1)) - parts))


class NeedsDecrypt(Exception):
    """A hardened session is complete but its chunks haven't passed the test decrypt. Raised inside the
    finalize transaction to roll it back: the decrypt then runs with no transaction or lock held."""

    def __init__(self, manifest: dict[str, Any], chunks: dict[int, tuple[str, bytes]]) -> None:
        super().__init__("test decrypt needed")
        self.manifest, self.chunks = manifest, chunks


async def mark_complete_if_done(conn, request: Request, row, chunks: dict[int, bytes], parts: set[int],
                                *, strict: bool = False, tested: dict[int, bytes] | None = None):
    """receiving → queued when the finalized set is all here (09 §5.1). Returns the current row. A hardened
    session completes only after its test decrypt (10 §4.10): no receipt for audio the server can't read.
    Only finalize ([strict]) runs it, outside any transaction (NeedsDecrypt); [tested] is what passed.
    Nor for events the signed manifest doesn't name: the parts must join into its `files.events` digest,
    and only then become the session's context events. A mismatch keeps the session open; with [strict]
    (finalize) it is also an error, so the phone hears why it gets no receipt."""
    missing, missing_parts = missing_of(row, chunks, parts)
    if row["manifest"] is not None and not missing and not missing_parts and row["state"] == "receiving":
        events = await verified_events(conn, request, row)
        if events is None:
            if strict:
                raise ApiError(409, "events_digest_mismatch",
                               "the stored event parts don't join into the manifest's files.events digest")
            return row
        if hardened(row) and tested != chunks:
            if not strict:
                return row  # the phone finalizes again after its last upload; that completes it
            rows = await (await conn.execute(
                "SELECT seq, object_key, sha256 FROM app.audio_chunk WHERE session_id = %s", (row["id"],))).fetchall()
            raise NeedsDecrypt(row["manifest"], {r["seq"]: (r["object_key"], bytes(r["sha256"])) for r in rows})
        await replace_context_events(conn, row["org_id"], row["id"], events)
        row = await (await conn.execute(
            """UPDATE app.session SET state = 'queued', completed_at = now(),
                   test_decrypted_at = CASE WHEN %s THEN now() END
               WHERE id = %s RETURNING *""", (hardened(row), row["id"]))).fetchone()
        if request.app.state.pipeline:  # speech to text, in this transaction: it runs if, and only if, we commit
            await enqueue_transcribe(conn, row["org_id"], row["id"])
    return row


async def verified_events(conn, request: Request, row) -> list | None:
    """The sealed events, if the stored parts, joined in order, are byte for byte the `events.jsonl` the
    signed manifest names; None otherwise. Parts are unsigned on arrival (anyone holding the upload token
    can send one first), so nothing from them is trusted until this check passes."""
    listed = row["manifest"]["files"]["events"]
    rows = await (await conn.execute(
        "SELECT part, object_key FROM app.session_events_part WHERE session_id = %s ORDER BY part",
        (row["id"],))).fetchall()
    body = b"".join([await request.app.state.store.get(r["object_key"]) for r in rows])
    if len(body) != listed["bytes"] or hashlib.sha256(body).hexdigest() != listed["sha256"]:
        return None
    try:
        return [parse_event(obj) for _, obj in ndjson_lines(body)]
    except (ValidationError, ApiError):
        return None


async def test_decrypt(request: Request, sid: str, manifest: dict[str, Any],
                       chunks: dict[int, tuple[str, bytes]]) -> tuple[dict[int, bytes], dict[int, bytes]]:
    """12 R3, 10 §4.10: open the Session key through the unwrap service, decrypt every chunk, and check the
    FLAC header and the plaintext digest the signed manifest names. Runs with no transaction or lock held:
    it calls the unwrap service and reads every chunk, which can take a while.

    Returns ({seq: digest} that passed, {seq: digest} that don't decrypt under the Session key). Only the
    phone and the unwrap service hold that key, so a chunk that doesn't open was stored by someone else
    (contract §4) and is dropped like any disowned chunk; but when none opens, the key is what's wrong
    (422 `decrypt_failed`). A chunk that opens to other audio than the manifest lists is the phone's own
    mistake (422 `chunk_plaintext_mismatch`). On a raise nothing is stored; the phone keeps everything."""
    unwrapper = request.app.state.unwrapper
    if unwrapper is None:
        raise ApiError(503, "hardened_unavailable", "this server can't open hardened sessions now")
    enc = manifest["enc"]
    try:
        keyset = await unwrapper.unwrap(enc["kid"], _b64u(enc["wrapped_dek"]), info(sid))
        key = StreamingKey.from_keyset(keyset)
    except UnwrapUnavailable as e:
        raise ApiError(503, "hardened_unavailable", str(e)) from e
    except DecryptError as e:
        raise ApiError(422, "decrypt_failed", f"the session key doesn't open: {e}") from e
    files = {c["seq"]: c for c in manifest["audio"]["chunks"]}
    passed: dict[int, bytes] = {}
    failed: dict[int, bytes] = {}
    errors: list[str] = []
    for seq, (object_key, sha) in sorted(chunks.items()):
        c = files[seq]
        data = await request.app.state.store.get(object_key)
        try:
            plain = decrypt_fve1(key, data, file_aad(sid, c["file"]))
        except DecryptError as e:
            failed[seq] = sha
            errors.append(f"chunk {seq} doesn't decrypt: {e}")
            continue
        if not plain.startswith(FLAC_MAGIC):
            raise ApiError(422, "chunk_plaintext_mismatch", f"chunk {seq} is not a FLAC stream once decrypted")
        if hashlib.sha256(plain).hexdigest() != c["sha256"] or len(plain) != c["bytes"]:
            raise ApiError(422, "chunk_plaintext_mismatch", f"chunk {seq} doesn't match the manifest's digest")
        passed[seq] = sha
    if failed and not passed:
        raise ApiError(422, "decrypt_failed", f"no chunk decrypts under the session key ({errors[0]})")
    return passed, failed


def _b64u(s: str) -> bytes:
    import base64

    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


async def result_push_token(conn, request: Request, before, after) -> str | None:
    """The device to tell "fetch your result" (T4.2), when this request completed the Session: queues the
    `session_result` event for that device's stream (plan 0.4) and returns its FCM token for the legacy push.
    Only the stub has results at completion; the pipeline tells the device itself, with `transcript_ready`
    when the words wait for its check and `session_result` when the report is made (pipeline/jobs.py)."""
    if request.app.state.fixtures is None or before["state"] != "receiving" or after["state"] != "queued":
        return None
    await emit(conn, after["org_id"], "device", "session_result", user_id=after["user_id"],
               device_id=after["device_id"], high=True)
    return await session_device_token(conn, after["id"])


async def push_result_ready(request: Request, token: str | None) -> None:
    # High priority: there is something to review (08 F9). Sent after the commit, best effort.
    await push_sync(request.app.state.push, token, high=True)


def session_view(row, chunks: dict[int, bytes], parts: set[int]) -> dict[str, Any]:
    missing, missing_parts = missing_of(row, chunks, parts)
    return {
        "id": row["id"], "state": row["state"], "stage": row["stage"], "outcome": row["outcome"],
        "urgent": row["urgent"], "urgent_throttled": row["urgent_throttled"],
        "device_id": str(row["device_id"]), "user_id": str(row["user_id"]), "t0_utc": iso(row["t0_utc"]),
        "chunks_received": len(chunks), "chunks_expected": row["expected_chunks"],
        "missing": missing, "missing_event_parts": missing_parts,
    }


def receipt(row, chunks: dict[int, bytes], key: OrgKey | None, endorsements: list[str]) -> dict[str, Any] | None:
    """12 R4 receipt, signed with the org's receipt key (T5.4): `jws` is a compact JWS whose payload is the
    JCS form of the other fields. The phone trusts the payload, never the unsigned copy beside it.
    `endorsements` lets a phone follow a key rotation from the key it pinned (signing.py)."""
    if row["completed_at"] is None or key is None:
        return None
    # A hardened session's stored digests are over ciphertext; the test decrypt proved the manifest's.
    digests = expected_digests(row) if hardened(row) else chunks
    fields = {
        "session_id": row["id"],
        "chunks": [{"seq": s, "sha256": digests[s].hex()} for s in sorted(chunks)],
        "manifest_sha256": bytes(row["manifest_sha256"]).hex(),
        "stored_at": iso(row["completed_at"]),
    }
    return {**fields, "jws": key.sign_receipt(fields), "endorsements": endorsements}


def object_prefix(p: Principal, sid: str) -> str:
    return f"org/{p.org_id}/s/{sid}"


class SessionAbandoned(ApiError):
    def __init__(self) -> None:
        super().__init__(409, "invalid_transition", "session is abandoned: the worker cancelled it")


def refuse_abandoned(row) -> None:
    if row["state"] == "abandoned":
        raise SessionAbandoned()


def discards_when_abandoned(route):
    """An upload route stores its object before its locked recheck, so one racing a cancel could leave
    an object behind the cancel's delete. When the recheck finds the session abandoned, delete again."""

    @functools.wraps(route)
    async def wrapped(*args, **kwargs):
        try:
            return await route(*args, **kwargs)
        except SessionAbandoned:
            await kwargs["objects"].delete_prefix(object_prefix(kwargs["p"], kwargs["sid"]))
            raise

    return wrapped


# ---- the seal sequence and the clock ----------------------------------------------------------

CLOCK_SKEW_MS = 5 * 60 * 1000


class SealConflict(ApiError):
    def __init__(self, device_id, seq: int, other: str) -> None:
        super().__init__(409, "seal_conflict", f"seal seq {seq} of this device was already used by another session")
        self.device_id, self.seq, self.other = device_id, seq, other


def seal_flags(m: SessionManifest, sha: bytes, received_ms: int, prev, nxt) -> list[dict[str, Any]]:
    """What looks wrong with a sealed Session's clock or hash link. Never a refusal: a phone offline for a
    week, or one whose earlier Session arrives later, is normal; these are for whoever audits the device
    (`fieldvoice-admin integrity`).

    The server can't read the phone's clock at recording time, so it checks what the phone can't hide:
    - `future`: the manifest's times are ahead of the server's clock when it arrives (a clock set forward);
    - `sealed_before_created`: the Session ended before it started on the wall clock (set back mid-way);
    - `sealed_before_previous` / `sealed_after_next`: seal times out of seq order against the nearest
      seals the server has on either side (the counter can't be set back, the wall clock can: the usual
      sign of a backdated Session);
    - `clock_jump`: on the same boot, the wall clock between two Sessions moved more than the monotonic
      clock did (both are in the manifest), so the time was changed in between;
    - `prev_mismatch` / `next_prev_mismatch`: the hash link to the neighbouring seal doesn't hold.
    Under DPoP (the default) every upload's proof `iat` must be within a minute of the server's clock, so
    the phone's clock is right when it uploads; what these catch is a clock that was wrong while it recorded.
    """
    seal = m.seal
    assert seal is not None
    flags: list[dict[str, Any]] = []

    def flag(code: str, detail: str) -> None:
        flags.append({"code": code, "detail": detail})

    for name, t in (("sealed_utc_ms", seal.sealed_utc_ms), ("created_utc_ms", m.created_utc_ms)):
        if t > received_ms + CLOCK_SKEW_MS:
            flag("future", f"{name} is {(t - received_ms) // 1000} s ahead of the server")
    if seal.sealed_utc_ms < m.created_utc_ms:
        flag("sealed_before_created", f"sealed {(m.created_utc_ms - seal.sealed_utc_ms) // 1000} s before it started")
    if (seal.seq == 1) != (seal.prev_sha256 is None):
        flag("prev_mismatch", "seq 1 must have no prev_sha256, and only seq 1")

    def jump(other) -> int | None:
        if other["boot"] != m.boot:
            return None
        wall = m.created_utc_ms - other["created_utc_ms"]
        mono = (m.start.mono_ns - other["start_mono_ns"]) // 1_000_000
        return wall - mono if abs(wall - mono) > CLOCK_SKEW_MS else None

    if prev is not None:
        if prev["sealed_utc_ms"] > seal.sealed_utc_ms:
            flag("sealed_before_previous", f"sealed before seq {prev['seq']}")
        if (prev["seq"] == seal.seq - 1 and seal.prev_sha256 is not None
                and bytes.fromhex(seal.prev_sha256) != bytes(prev["manifest_sha256"])):
            flag("prev_mismatch", f"prev_sha256 is not seq {prev['seq']}'s manifest")
        if (d := jump(prev)) is not None:
            flag("clock_jump", f"the wall clock moved {d // 1000} s more than the monotonic clock since seq {prev['seq']}")
    if nxt is not None:
        if nxt["sealed_utc_ms"] < seal.sealed_utc_ms:
            flag("sealed_after_next", f"sealed after seq {nxt['seq']}")
        if nxt["seq"] == seal.seq + 1 and nxt["prev_sha256"] is not None and bytes(nxt["prev_sha256"]) != sha:
            flag("next_prev_mismatch", f"seq {nxt['seq']} links to another manifest")
        if (d := jump(nxt)) is not None:
            flag("clock_jump", f"the wall clock moved {-d // 1000} s more than the monotonic clock until seq {nxt['seq']}")
    return flags


async def record_seal(conn, p: Principal, device_id: UUID, m: SessionManifest, sha: bytes, disposition: str,
                      rid: str) -> bool:
    """Writes the Session's place in its device's seal sequence; False when it was already there (a repeat).
    A seq another session already holds is a SealConflict; a session discarded before can't be finalized
    (SessionAbandoned) and one finalized can't be discarded."""
    seal = m.seal
    if seal is None:  # an older phone: nothing to record
        return False
    mine = await (await conn.execute("SELECT * FROM app.device_seal WHERE session_id = %s", (m.session_id,))).fetchone()
    if mine is not None:
        if bytes(mine["manifest_sha256"]) != sha:
            raise ApiError(409, "session_conflict", "the session was sealed with another manifest")
        if mine["disposition"] == disposition:
            return False
        if mine["disposition"] == "discarded":
            raise SessionAbandoned()
        raise ApiError(409, "invalid_transition", "session is finalized and can't be discarded")
    held = await (await conn.execute("SELECT session_id FROM app.device_seal WHERE device_id = %s AND seq = %s",
                                     (device_id, seal.seq))).fetchone()
    if held is not None:
        raise SealConflict(device_id, seal.seq, held["session_id"])
    # The nearest seals on either side that the server has: a gap between doesn't hide a backdated one.
    prev = await (await conn.execute("SELECT * FROM app.device_seal WHERE device_id = %s AND seq < %s "
                                     "ORDER BY seq DESC LIMIT 1", (device_id, seal.seq))).fetchone()
    nxt = await (await conn.execute("SELECT * FROM app.device_seal WHERE device_id = %s AND seq > %s "
                                    "ORDER BY seq LIMIT 1", (device_id, seal.seq))).fetchone()
    flags = seal_flags(m, sha, int(datetime.now(UTC).timestamp() * 1000), prev, nxt)
    ins = await (await conn.execute(
        """INSERT INTO app.device_seal (org_id, device_id, seq, session_id, manifest_sha256, prev_sha256, sealed_utc_ms,
               created_utc_ms, boot, start_mono_ns, disposition, flags)
           VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s) ON CONFLICT DO NOTHING RETURNING seq""",
        (p.org_id, device_id, seal.seq, m.session_id, sha,
         bytes.fromhex(seal.prev_sha256) if seal.prev_sha256 else None, seal.sealed_utc_ms, m.created_utc_ms,
         m.boot, m.start.mono_ns, disposition, psycopg.types.json.Jsonb(flags)))).fetchone()
    if ins is None:  # a concurrent finalize took the seq (or this session) first
        other = await (await conn.execute("SELECT session_id FROM app.device_seal WHERE device_id = %s AND seq = %s",
                                          (device_id, seal.seq))).fetchone()
        raise SealConflict(device_id, seal.seq, other["session_id"] if other else m.session_id)
    if flags:
        await audit.record(conn, p.org_id, str(p.user_id), "seal.flagged", m.session_id,
                           {"device_id": str(device_id), "seq": seal.seq, "flags": flags}, rid)
    return True


async def audit_seal_conflict(database: Database, p: Principal, e: SealConflict, sid: str, rid: str) -> None:
    await audit.record_refusal(database, p, "seal.conflict", sid,
                               {"device_id": str(e.device_id), "seq": e.seq, "held_by": e.other}, rid)


# ---- PUT /sessions/{sid} ---------------------------------------------------------------------


@router.put("/sessions/{sid}", operation_id="putSession")
async def put_session(sid: Sid, request: Request, p: Principal = Depends(require(UPLOAD, READ)),
                      database: Database = Depends(db)):
    raw = await read_json(request, 64 * 1024)
    try:
        opened = SessionOpen.model_validate(raw)
    except (ValidationError, ValueError) as e:
        errors = validation_errors(e) if isinstance(e, ValidationError) else [{"pointer": "", "message": str(e)}]
        raise ApiError(400, "invalid_request", "body is not a valid session open", errors=errors) from e
    if opened.session_id != sid:
        raise ApiError(400, "invalid_request", "session_id must equal the path id")
    if opened.user_id != p.sub:  # the manifest must repeat it (an immutable field), so it is the caller's too
        raise ApiError(422, "schema_invalid_fields", "user_id must be the caller's subject")
    body = dump(opened)
    settings = request.app.state.settings

    async with database.as_principal(p, request.state.request_id) as conn:
        device = await own_device(conn, p, opened.device.device_id, lock=bool(opened.urgent_hint))
        existing = await (await conn.execute("SELECT * FROM app.session WHERE id = %s", (sid,))).fetchone()
        if existing is None:
            if await (await conn.execute("SELECT 1 FROM app.device_seal WHERE session_id = %s AND disposition = "
                                         "'discarded'", (sid,))).fetchone():
                raise SessionAbandoned()  # the worker trashed it after sealing (discardSession)
            await check_open_quota(conn, p, settings)
            throttled = False
            if opened.urgent_hint:
                throttled = await over_urgent_limit(conn, device, settings)
            row = await (await conn.execute(
                """INSERT INTO app.session (org_id, id, user_id, device_id, shift_id, purpose, tool_id, pipeline_id,
                       schema_version, trigger, tz, t0_utc, open_body, urgent_hint, urgent, urgent_throttled)
                   VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, to_timestamp(%s / 1000.0), %s, %s, %s, %s)
                   ON CONFLICT (org_id, id) DO NOTHING RETURNING *""",
                (p.org_id, sid, p.user_id, device, opened.shift_id, opened.purpose, opened.tool.id,
                 opened.tool.pipeline_id, opened.schema_version, opened.start.trigger, opened.tz,
                 opened.created_utc_ms, psycopg.types.json.Jsonb(body), bool(opened.urgent_hint),
                 bool(opened.urgent_hint), throttled))).fetchone()
            if row is not None:
                if opened.urgent_hint:
                    await create_placeholder(conn, row, opened, throttled=throttled)
                    await fastpath.enqueue(conn, row, throttled)   # on the map before transcription (plan 3.2)
                return JSONResponse(session_view(row, {}, set()), status_code=201)
            # Lost an insert race, or the id belongs to someone this caller can't see.
            existing = await (await conn.execute("SELECT * FROM app.session WHERE id = %s", (sid,))).fetchone()
        if existing is None or existing["user_id"] != p.user_id:
            # Another worker's (or, under a supervisor token, another device's) session: never reveal it.
            raise not_found("no such session")
        conflicts = open_conflicts(existing["open_body"], body)
        if conflicts:
            raise ApiError(409, "session_conflict", f"immutable fields differ: {', '.join(conflicts)}")
        if opened.urgent_hint and not existing["urgent_hint"] and existing["state"] == "receiving":
            existing = await upgrade_to_urgent(conn, existing, opened, device, settings)
        chunks, parts = await stored_chunks(conn, sid), await stored_parts(conn, sid)
        return JSONResponse(session_view(existing, chunks, parts), status_code=200)


async def over_urgent_limit(conn, device: UUID, settings) -> bool:
    """12 R7: the urgent-hint limit, per device and per user (enrolling more installs doesn't buy more
    alerts). The caller holds the device row lock; the user row lock taken here covers their other devices."""
    user = (await (await conn.execute(
        "SELECT user_id FROM app.device WHERE id = %s", (device,))).fetchone())["user_id"]
    await conn.execute("SELECT 1 FROM app.app_user WHERE id = %s FOR UPDATE", (user,))
    n = await (await conn.execute(
        """SELECT count(*) FILTER (WHERE device_id = %s) AS device, count(*) AS user
           FROM app.session WHERE user_id = %s AND urgent_hint AND created_at > now() - interval '1 hour'""",
        (device, user))).fetchone()
    limit = settings.urgent_hints_per_device_per_hour
    return n["device"] >= limit or n["user"] >= limit


async def check_open_quota(conn, p: Principal, settings) -> None:
    """A worker opens a few sessions a day and finalizes them; one opening session after session (each
    able to store hundreds of chunks) would fill the object store. Counted under the user row lock."""
    await conn.execute("SELECT 1 FROM app.app_user WHERE id = %s FOR UPDATE", (p.user_id,))
    n = await (await conn.execute(
        """SELECT count(*) AS n FROM app.session WHERE user_id = %s AND state = 'receiving'
           AND manifest IS NULL AND created_at > now() - interval '1 day'""", (p.user_id,))).fetchone()
    if n["n"] >= settings.max_open_sessions_per_user_per_day:
        raise ApiError(429, "rate_limited", "too many unfinished sessions today; finish or cancel some first",
                       headers={"Retry-After": "3600"})


async def upgrade_to_urgent(conn, row, opened: SessionOpen, device: UUID, settings):
    """The hint came after the start (T3.6): a repeat open with `urgent_hint` while the session is still
    receiving. Same limit and placeholder as an urgent open; the hint never turns off again."""
    throttled = await over_urgent_limit(conn, device, settings)
    row = await (await conn.execute(
        """UPDATE app.session SET urgent_hint = true, urgent = true, urgent_throttled = %s,
               open_body = jsonb_set(open_body, '{urgent_hint}', 'true')
           WHERE id = %s AND NOT urgent_hint RETURNING *""", (throttled, row["id"]))).fetchone()
    if row is not None:
        await create_placeholder(conn, row, opened, throttled=throttled)
        await fastpath.enqueue(conn, row, throttled)
    return row or await (await conn.execute("SELECT * FROM app.session WHERE id = %s", (opened.session_id,))).fetchone()


async def own_device(conn, p: Principal, device_id: str, *, lock: bool = False) -> UUID:
    try:
        did = UUID(device_id)
    except ValueError:
        raise ApiError(403, "device_not_owned", "device_id is not an enrolled device") from None
    row = await (await conn.execute(
        "SELECT id, user_id, revoked_at FROM app.device WHERE id = %s" + (" FOR UPDATE" if lock else ""),
        (did,))).fetchone()
    if row is None or row["user_id"] != p.user_id:
        raise ApiError(403, "device_not_owned", "device_id is not one of your enrolled devices")
    if row["revoked_at"] is not None:
        raise ApiError(403, "device_revoked", "device revoked")
    return did


# ---- PUT/HEAD /sessions/{sid}/chunks/{seq} ---------------------------------------------------


@router.put("/sessions/{sid}/chunks/{seq}", operation_id="putChunk")
@discards_when_abandoned
async def put_chunk(
    sid: Sid, seq: Seq, request: Request,
    repr_digest_header: Annotated[str | None, Header(alias="Repr-Digest")] = None,
    offset_ms: Annotated[int | None, Header(alias="X-Chunk-Offset-Ms", ge=0)] = None,
    duration_ms: Annotated[int | None, Header(alias="X-Chunk-Duration-Ms", ge=1)] = None,
    p: Principal = Depends(require(UPLOAD, READ)), database: Database = Depends(db),
    objects: ObjectStore = Depends(store),
):
    declared = parse_repr_digest(repr_digest_header)
    if offset_ms is None or duration_ms is None:
        raise ApiError(400, "invalid_request", "X-Chunk-Offset-Ms and X-Chunk-Duration-Ms are required")
    require_media_type(request, "audio/flac", FVE1_TYPE)
    # Hardened (T5.8, 12 R3): the ciphertext as the phone stores it; Repr-Digest is over those bytes.
    encrypted = request.headers.get("content-type", "").split(";")[0].strip().lower() == FVE1_TYPE
    if encrypted and request.app.state.unwrapper is None:
        raise ApiError(503, "hardened_unavailable", "this server can't open hardened sessions now")
    rid = request.state.request_id
    limit = request.app.state.settings.max_parts_before_manifest

    # 1–2. The session is the caller's and accepts chunks; an existing row decides 200 or 409.
    async with database.as_principal(p, rid) as conn:
        row = await load_session(conn, p, sid, own=True)
        check_chunk_allowed(row, seq, declared, encrypted, limit)
        dup = await (await conn.execute(
            "SELECT sha256, received_at, encrypted FROM app.audio_chunk WHERE session_id = %s AND seq = %s",
            (sid, seq))).fetchone()
    if dup is not None:
        return chunk_dup_or_conflict(seq, bytes(dup["sha256"]), declared, dup["received_at"], dup["encrypted"])

    # 3. Bounded read (413), then 4. the digest (422). Nothing is stored before both pass.
    body = await read_body(request, request.app.state.settings.max_chunk_bytes)
    if not body.startswith(FVE1_MAGIC if encrypted else FLAC_MAGIC):
        raise ApiError(415, "unsupported_media_type", "not an FVE1 file" if encrypted else "not a FLAC stream")
    actual = hashlib.sha256(body).digest()
    if actual != declared:
        raise ApiError(422, "digest_mismatch", "body does not match Repr-Digest")

    # The key carries the whole digest, so a racing PUT with other bytes can never overwrite stored evidence
    # (a 64-bit prefix could be collided on purpose: about 2^32 hashes).
    ext, ctype = ("fve1", FVE1_TYPE) if encrypted else ("flac", "audio/flac")
    key = f"{object_prefix(p, sid)}/audio/{seq:05d}-{actual.hex()}.{ext}"
    await objects.put(key, body, ctype)

    # 5. Row + state change in one transaction; 6. commit, then answer.
    async with database.as_principal(p, rid) as conn:
        row = await load_session(conn, p, sid, own=True, lock=True)
        check_chunk_allowed(row, seq, actual, encrypted, limit)
        ins = await (await conn.execute(
            """INSERT INTO app.audio_chunk (org_id, session_id, seq, object_key, sha256, bytes, offset_ms, dur_ms,
                   encrypted)
               VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s) ON CONFLICT DO NOTHING RETURNING received_at""",
            (p.org_id, sid, seq, key, actual, len(body), offset_ms, duration_ms, encrypted))).fetchone()
        if ins is None:
            dup = await (await conn.execute(
                "SELECT sha256, received_at, encrypted FROM app.audio_chunk WHERE session_id = %s AND seq = %s",
                (sid, seq))).fetchone()
            return chunk_dup_or_conflict(seq, bytes(dup["sha256"]), actual, dup["received_at"], dup["encrypted"])
        done = await mark_complete_if_done(conn, request, row, await stored_chunks(conn, sid),
                                           await stored_parts(conn, sid))
        token = await result_push_token(conn, request, row, done)
    await push_result_ready(request, token)
    return JSONResponse({"status": "stored", "seq": seq, "sha256": actual.hex(), "received_at": iso(ins["received_at"]),
                         "encrypted": encrypted}, status_code=201)


def check_chunk_allowed(row, seq: int, digest: bytes, encrypted: bool, limit: int) -> None:
    refuse_abandoned(row)
    if row["state"] not in ("receiving", "queued"):
        raise ApiError(409, "invalid_transition", f"session is {row['state']}")
    check_before_manifest(row, seq, limit, "chunk")
    # One session, one mode (12 R3). Before the manifest the server can't tell which mode is the phone's,
    # and refusing the second mode would let whoever uploaded first block the session; finalize drops what
    # the manifest disowns. After it, a chunk in the other mode is refused.
    expected = expected_digests(row)
    if row["manifest"] is not None:
        if seq not in expected:
            raise ApiError(409, "session_conflict", f"the sealed manifest has no chunk {seq}")
        if hardened(row) != encrypted:
            raise ApiError(409, "session_conflict", "the manifest declares hardened mode: chunks must be encrypted"
                           if hardened(row) else "the manifest has no enc block: chunks can't be encrypted")
        # An encrypted chunk's digest is over ciphertext; its plaintext digest is checked by the test decrypt.
        if not encrypted and expected[seq] != digest:
            raise ApiError(409, "chunk_digest_mismatch", f"the sealed manifest lists another digest for chunk {seq}")


def chunk_dup_or_conflict(seq: int, stored: bytes, sent: bytes, received_at, encrypted: bool) -> JSONResponse:
    if stored != sent:
        raise ApiError(409, "chunk_digest_mismatch", f"chunk {seq} is already stored with another digest")
    return JSONResponse({"status": "duplicate", "seq": seq, "sha256": stored.hex(), "received_at": iso(received_at),
                         "encrypted": encrypted}, status_code=200)


@router.head("/sessions/{sid}/chunks/{seq}", operation_id="headChunk")
async def head_chunk(sid: Sid, seq: Seq, request: Request, p: Principal = Depends(require(UPLOAD, READ)),
                     database: Database = Depends(db)):
    async with database.as_principal(p, request.state.request_id) as conn:
        await load_session(conn, p, sid, own=True)
        row = await (await conn.execute(
            "SELECT sha256 FROM app.audio_chunk WHERE session_id = %s AND seq = %s", (sid, seq))).fetchone()
    if row is None:
        return Response(status_code=404)
    return Response(status_code=200, headers={"Repr-Digest": repr_digest(bytes(row["sha256"]))})


# ---- PUT /sessions/{sid}/events/{part} -------------------------------------------------------


@router.put("/sessions/{sid}/events/{part}", operation_id="putEvents")
@discards_when_abandoned
async def put_events(
    sid: Sid, part: Part, request: Request,
    repr_digest_header: Annotated[str | None, Header(alias="Repr-Digest")] = None,
    p: Principal = Depends(require(UPLOAD, READ)), database: Database = Depends(db),
    objects: ObjectStore = Depends(store),
):
    declared = parse_repr_digest(repr_digest_header)
    require_media_type(request, "application/x-ndjson")
    rid = request.state.request_id
    limit = request.app.state.settings.max_parts_before_manifest
    async with database.as_principal(p, rid) as conn:
        row = await load_session(conn, p, sid, own=True)
        check_part_allowed(row, part, limit)
        dup = await (await conn.execute(
            "SELECT sha256, received_at FROM app.session_events_part WHERE session_id = %s AND part = %s",
            (sid, part))).fetchone()
    if dup is not None:
        return part_dup_or_conflict(part, bytes(dup["sha256"]), declared, dup["received_at"])

    body, actual, events = await read_events(request, declared)

    key = f"{object_prefix(p, sid)}/events/{part:04d}-{actual.hex()}.jsonl"
    await objects.put(key, body, "application/x-ndjson")

    async with database.as_principal(p, rid) as conn:
        row = await load_session(conn, p, sid, own=True, lock=True)
        check_part_allowed(row, part, limit)
        ins = await (await conn.execute(
            """INSERT INTO app.session_events_part (org_id, session_id, part, object_key, sha256, n_events)
               VALUES (%s, %s, %s, %s, %s, %s) ON CONFLICT DO NOTHING RETURNING received_at""",
            (p.org_id, sid, part, key, actual, len(events)))).fetchone()
        if ins is None:
            dup = await (await conn.execute(
                "SELECT sha256, received_at FROM app.session_events_part WHERE session_id = %s AND part = %s",
                (sid, part))).fetchone()
            return part_dup_or_conflict(part, bytes(dup["sha256"]), actual, dup["received_at"])
        done = await mark_complete_if_done(conn, request, row, await stored_chunks(conn, sid),
                                           await stored_parts(conn, sid))
        token = await result_push_token(conn, request, row, done)
    await push_result_ready(request, token)
    return JSONResponse({"status": "stored", "part": part, "sha256": actual.hex(), "received_at": iso(ins["received_at"])},
                        status_code=201)


async def read_events(request: Request, declared: bytes):
    """The NDJSON body, its digest (checked against `Repr-Digest`) and its events (each schema-checked)."""
    body = await read_body(request, request.app.state.settings.max_ndjson_bytes)
    actual = hashlib.sha256(body).digest()
    if actual != declared:
        raise ApiError(422, "digest_mismatch", "body does not match Repr-Digest")
    events, errors = [], []
    for n, obj in ndjson_lines(body):
        try:
            events.append(parse_event(obj))
        except ValidationError as e:
            errors += validation_errors(e, prefix=f"/{n}")
    if errors:
        raise ApiError(422, "schema_invalid_fields", "events do not match session-event.schema.json", errors=errors)
    return body, actual, events


async def replace_context_events(conn, org_id, sid: str, events) -> None:
    """The verified sealed events become the session's context events, replacing any urgent preview."""
    await conn.execute("DELETE FROM app.context_event WHERE session_id = %s", (sid,))
    await insert_context_events(conn, org_id, sid, events)


async def insert_context_events(conn, org_id, sid: str, events) -> None:
    """Context events, keyed so a repeat (a partial copy sent again) is a no-op."""
    async with conn.cursor() as cur:
        await cur.executemany(
            """INSERT INTO app.context_event (org_id, session_id, kind, t_mono_ns, boot, seq, utc, payload,
                   accuracy_m, geom)
               VALUES (%s, %s, %s, %s, %s, %s, to_timestamp(%s / 1000.0), %s, %s,
                       CASE WHEN %s::float8 IS NULL THEN NULL
                            ELSE ST_SetSRID(ST_MakePoint(%s, %s), 4326)::geography END)
               ON CONFLICT DO NOTHING""",
            [event_row(org_id, sid, e) for e in events])


# ---- PUT /sessions/{sid}/partial-events ------------------------------------------------------


@router.put("/sessions/{sid}/partial-events", operation_id="putPartialEvents")
@discards_when_abandoned
async def put_partial_events(
    sid: Sid, request: Request,
    repr_digest_header: Annotated[str | None, Header(alias="Repr-Digest")] = None,
    p: Principal = Depends(require(UPLOAD, READ)), database: Database = Depends(db),
    objects: ObjectStore = Depends(store),
):
    """An urgent session's events so far, while it records (T3.6, 09 §4.7). Replaces the last copy."""
    declared = parse_repr_digest(repr_digest_header)
    require_media_type(request, "application/x-ndjson")
    rid = request.state.request_id
    async with database.as_principal(p, rid) as conn:
        check_partial_allowed(await load_session(conn, p, sid, own=True))
    body, actual, events = await read_events(request, declared)
    await objects.put(f"{object_prefix(p, sid)}/events/partial.jsonl", body, "application/x-ndjson")
    async with database.as_principal(p, rid) as conn:
        check_partial_allowed(await load_session(conn, p, sid, own=True, lock=True))
        await insert_context_events(conn, p.org_id, sid, events)
    return JSONResponse({"status": "stored", "events": len(events), "sha256": actual.hex()}, status_code=200)


def check_partial_allowed(row) -> None:
    refuse_abandoned(row)
    # A preview for dispatch while an urgent report records (T3.6); the sealed events replace it.
    if not row["urgent_hint"]:
        raise ApiError(409, "invalid_transition", "partial events are only for an urgent session")
    if row["state"] != "receiving" or row["manifest"] is not None:
        raise ApiError(409, "invalid_transition", f"session is {row['state']}{' and finalized' if row['manifest'] is not None else ''}")


# ---- PUT /sessions/{sid}/draft ---------------------------------------------------------------


@router.put("/sessions/{sid}/draft", operation_id="putDraft")
@discards_when_abandoned
async def put_draft(
    sid: Sid, request: Request,
    repr_digest_header: Annotated[str | None, Header(alias="Repr-Digest")] = None,
    p: Principal = Depends(require(UPLOAD, READ)), database: Database = Depends(db),
    objects: ObjectStore = Depends(store),
):
    """The phone's on-device draft transcript, `draft.json` (plan T5.17). Kept as the phone's preview: the
    pipeline never extracts from it (it transcribes the audio itself), so nothing here feeds a report."""
    declared = parse_repr_digest(repr_digest_header)
    require_media_type(request, "application/json")
    rid = request.state.request_id
    async with database.as_principal(p, rid) as conn:
        row = await load_session(conn, p, sid, own=True)
        check_draft_allowed(row, declared, await stored_encryption(conn, sid))
        dup = await stored_draft(conn, sid)
    if dup is not None:
        return draft_dup_or_conflict(dup, declared)

    body = await read_body(request, MAX_DRAFT_BYTES)
    actual = hashlib.sha256(body).digest()
    if actual != declared:
        raise ApiError(422, "digest_mismatch", "body does not match Repr-Digest")
    try:
        draft = DraftTranscript.model_validate_json(body)
    except ValidationError as e:
        raise ApiError(422, "schema_invalid_fields", "body does not match draft-transcript.schema.json",
                       errors=validation_errors(e)) from e
    if draft.session_id != sid:
        raise ApiError(422, "schema_invalid_fields", "session_id must equal the path id")

    key = f"{object_prefix(p, sid)}/draft-{actual.hex()}.json"
    await objects.put(key, body, "application/json")

    async with database.as_principal(p, rid) as conn:
        row = await load_session(conn, p, sid, own=True, lock=True)
        check_draft_allowed(row, actual, await stored_encryption(conn, sid))
        ins = await (await conn.execute(
            """INSERT INTO app.session_draft (org_id, session_id, object_key, sha256, bytes, engine, model_id,
                   n_words, audio_ms)
               VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s) ON CONFLICT DO NOTHING RETURNING *""",
            (p.org_id, sid, key, actual, len(body), draft.engine.id, draft.engine.model_id, len(draft.words),
             draft.audio_ms))).fetchone()
        if ins is None:
            return draft_dup_or_conflict(await stored_draft(conn, sid), actual)
    return JSONResponse(draft_receipt("stored", ins), status_code=201)


async def stored_draft(conn, sid: str):
    return await (await conn.execute("SELECT * FROM app.session_draft WHERE session_id = %s", (sid,))).fetchone()


def check_draft_allowed(row, digest: bytes, encryption: dict[int, bool]) -> None:
    refuse_abandoned(row)
    if row["state"] not in ("receiving", "queued"):
        raise ApiError(409, "invalid_transition", f"session is {row['state']}")
    # The audio of a hardened session is readable only with the org's key (12 R3): its words don't travel in
    # plaintext beside it.
    if hardened(row) or any(encryption.values()):
        raise ApiError(409, "session_conflict", "a hardened session does not upload a plaintext draft")
    if row["manifest"] is not None:
        listed = (row["manifest"].get("files") or {}).get("draft")
        if listed is None:
            raise ApiError(409, "session_conflict", "the sealed manifest lists no draft")
        if bytes.fromhex(listed["sha256"]) != digest:
            raise ApiError(409, "session_conflict", "the sealed manifest lists another draft digest")


async def drop_disowned_draft(conn, p: Principal, row, draft, rid: str) -> list[str]:
    """Finalize: a stored draft the signed manifest doesn't list, or lists with another digest, was sent by
    someone else before the phone (anyone holding the upload token can). It used to make every finalize
    409 for good; the draft is optional, so it is deleted instead and the phone may send its own. Returns
    the object keys to delete after the commit."""
    if draft is None or row["manifest"] is None or row["state"] not in ("receiving", "queued"):
        return []
    listed = (row["manifest"].get("files") or {}).get("draft")
    if listed is not None and bytes.fromhex(listed["sha256"]) == bytes(draft["sha256"]):
        return []
    await conn.execute("DELETE FROM app.session_draft WHERE session_id = %s", (row["id"],))
    await audit.record(conn, p.org_id, str(p.user_id), "session.draft_dropped", row["id"],
                       {"reason": "the signed manifest lists another draft or none",
                        "sha256": bytes(draft["sha256"]).hex()}, rid)
    return [draft["object_key"]]


def draft_dup_or_conflict(dup, sent: bytes) -> JSONResponse:
    if bytes(dup["sha256"]) != sent:
        raise ApiError(409, "chunk_digest_mismatch", "a draft is already stored with another digest")
    return JSONResponse(draft_receipt("duplicate", dup), status_code=200)


def draft_receipt(status: str, row) -> dict[str, Any]:
    return {"status": status, "sha256": bytes(row["sha256"]).hex(), "words": row["n_words"],
            "received_at": iso(row["received_at"])}


def event_row(org_id, sid: str, e) -> tuple:
    d = dump(e)
    lat, lon = (d.get("lat"), d.get("lon")) if e.type == "location" else (None, None)
    return (org_id, sid, e.type, e.t_mono_ns, e.boot, e.seq, e.t_utc_ms, psycopg.types.json.Jsonb(d),
            d.get("acc_m") if e.type == "location" else None, lon, lon, lat)


def check_part_allowed(row, part: int, limit: int) -> None:
    refuse_abandoned(row)
    if row["state"] not in ("receiving", "queued"):
        raise ApiError(409, "invalid_transition", f"session is {row['state']}")
    check_before_manifest(row, part, limit, "event part")
    if row["manifest"] is not None and part > row["events_parts"]:
        raise ApiError(409, "session_conflict", f"finalize declared {row['events_parts']} event parts")


def check_before_manifest(row, n: int, limit: int, what: str) -> None:
    """Until the manifest names how many there are, numbers stop at [limit]: one session can't take
    9999 chunks of 8 MiB (about 78 GiB) before it is ever finalized."""
    if row["manifest"] is None and n > limit:
        raise ApiError(409, "session_conflict", f"no {what} beyond {limit} before the session is finalized")


def part_dup_or_conflict(part: int, stored: bytes, sent: bytes, received_at) -> JSONResponse:
    if stored != sent:
        raise ApiError(409, "chunk_digest_mismatch", f"event part {part} is already stored with another digest")
    return JSONResponse({"status": "duplicate", "part": part, "sha256": stored.hex(), "received_at": iso(received_at)},
                        status_code=200)


# ---- POST /sessions/{sid}/finalize -----------------------------------------------------------


class FinalizeBody(BaseModel):
    model_config = ConfigDict(extra="forbid")
    manifest: dict[str, Any]
    manifest_jws: Annotated[str, Field(min_length=1, max_length=4096)]
    events_parts: Annotated[int, Field(ge=0, le=9999)]


@router.post("/sessions/{sid}/finalize", operation_id="finalizeSession")
async def finalize(sid: Sid, request: Request, p: Principal = Depends(require(UPLOAD, READ)),
                   database: Database = Depends(db)):
    raw = await read_json(request, 512 * 1024)
    try:
        body = FinalizeBody.model_validate(raw)
        manifest = SessionManifest.model_validate(body.manifest)
    except ValidationError as e:
        raise ApiError(400, "invalid_request", "body is not a valid finalize request", errors=validation_errors(e)) from e
    except ValueError as e:
        raise ApiError(400, "invalid_request", str(e)) from e
    if manifest.session_id != sid:
        raise ApiError(422, "schema_invalid_fields", "manifest.session_id must equal the path id")
    seqs = [c.seq for c in manifest.audio.chunks]
    if sorted(seqs) != list(range(1, len(seqs) + 1)):
        raise ApiError(422, "schema_invalid_fields", "manifest chunk seqs must be exactly 1..n")
    try:
        manifest_sha = hashlib.sha256(jcs(body.manifest)).digest()
    except ValueError as e:  # a number JCS can't carry, e.g. an integer beyond a double
        raise ApiError(422, "schema_invalid_fields", str(e)) from e

    rid = request.state.request_id
    tested: dict[int, bytes] | None = None
    undecryptable: dict[int, bytes] = {}
    try:
        for _ in range(3):
            try:
                return await finalize_tx(request, p, database, sid, body, manifest, manifest_sha, seqs, tested,
                                         undecryptable)
            except NeedsDecrypt as need:  # the transaction rolled back; decrypt with nothing held, then redo it
                tested, undecryptable = await test_decrypt(request, sid, need.manifest, need.chunks)
    except SealConflict as e:
        await audit_seal_conflict(database, p, e, sid, rid)
        raise
    raise ApiError(409, "session_conflict", "the session's chunks kept changing during the test decrypt; finalize again")


async def finalize_tx(request: Request, p: Principal, database: Database, sid: str, body: FinalizeBody,
                      manifest: SessionManifest, manifest_sha: bytes, seqs: list[int],
                      tested: dict[int, bytes] | None, undecryptable: dict[int, bytes]) -> JSONResponse:
    rid = request.state.request_id
    async with database.as_principal(p, rid) as conn:
        row = await load_session(conn, p, sid, own=True, lock=True)
        refuse_abandoned(row)
        await check_manifest_signature(conn, row["device_id"], body)
        conflicts = open_conflicts(row["open_body"], dump(manifest))
        if conflicts:
            raise ApiError(409, "session_conflict", f"manifest differs from the session open: {', '.join(conflicts)}")
        if row["manifest"] is not None:
            if bytes(row["manifest_sha256"]) != manifest_sha or row["events_parts"] != body.events_parts:
                raise ApiError(409, "session_conflict", "the session was already finalized with another manifest")
        else:
            row = await (await conn.execute(
                """UPDATE app.session SET manifest = %s, manifest_sha256 = %s, manifest_jws = %s, expected_chunks = %s,
                       events_parts = %s, finalized_at = now()
                   WHERE id = %s RETURNING *""",
                (psycopg.types.json.Jsonb(body.manifest), manifest_sha, body.manifest_jws, len(seqs),
                 body.events_parts, sid))).fetchone()
            await audit.record(conn, p.org_id, str(p.user_id), "session.finalized", sid,
                               {"manifest_sha256": manifest_sha.hex(),
                                "seal_seq": manifest.seal.seq if manifest.seal else None}, rid)
        await record_seal(conn, p, row["device_id"], manifest, manifest_sha, "finalized", rid)
        chunks, parts = await stored_chunks(conn, sid), await stored_parts(conn, sid)
        encryption = await stored_encryption(conn, sid)
        expected = expected_digests(row)
        if hardened(row):
            await check_upload_key(conn, row["manifest"]["enc"]["kid"])
        dropped = await drop_disowned(conn, p, row, chunks, encryption, rid)
        dropped |= await delete_chunks(conn, p, row, {s: d for s, d in undecryptable.items() if chunks.get(s) == d},
                                       encryption, rid, "it doesn't decrypt under the session key")
        for seq in dropped:
            del chunks[seq]
        dropped_draft = await drop_disowned_draft(conn, p, row, await stored_draft(conn, sid), rid)
        dropped_parts = await drop_disowned_parts(conn, request, p, row, parts, rid)
        parts -= set(dropped_parts)
        if dropped_parts:
            row = await (await conn.execute("SELECT * FROM app.session WHERE id = %s", (sid,))).fetchone()
        before, row = row, await mark_complete_if_done(conn, request, row, chunks, parts, strict=True, tested=tested)
        token = await result_push_token(conn, request, before, row)
        view = session_view(row, chunks, parts)
        keys = request.app.state.receipt_keys
        key = await keys.current(conn, p.org_id) if row["completed_at"] else None
        rcpt = receipt(row, chunks, key, await keys.endorsements(conn) if key else [])
    for key_ in [*dropped.values(), *dropped_parts.values(), *dropped_draft]:  # after the commit; no ledger row points at them now
        await request.app.state.store.delete(key_)
    await push_result_ready(request, token)
    return JSONResponse({"session": view, "receipt": rcpt}, status_code=200 if rcpt else 202)


async def drop_disowned(conn, p: Principal, row, chunks: dict[int, bytes], encryption: dict[int, bool],
                        rid: str) -> dict[int, str]:
    """Chunks the signed manifest disowns, deleted so the phone can upload its own (contract §4). Before
    the manifest, anyone holding the upload token could store a chunk first; the ledger keeps the first
    one per seq, so a squatted chunk used to block the session for good. Disowned: a seq the manifest
    doesn't list; in a hardened session every plaintext chunk; otherwise every encrypted chunk and every
    plaintext one with another digest. (An encrypted chunk of a hardened session is judged by the test
    decrypt instead.) Returns {seq: object key}; the session then answers 202 with them in `missing`."""
    expected, hard = expected_digests(row), hardened(row)
    bad = [seq for seq, sha in chunks.items()
           if seq not in expected or encryption[seq] != hard or (not hard and expected[seq] != sha)]
    return await delete_chunks(conn, p, row, {seq: chunks[seq] for seq in bad}, encryption, rid,
                               "the signed manifest lists other content")


MAX_EVENT_RESETS = 3


async def drop_disowned_parts(conn, request: Request, p: Principal, row, parts: set[int], rid: str) -> dict[int, str]:
    """Event parts the signed manifest disowns, deleted so the phone can send its own (contract §4, for
    events). Parts are unsigned on arrival, and the ledger keeps the first one per part number, so a part
    someone else sent first used to block the session for good. Disowned: every part numbered beyond the
    manifest's `events_parts`; and, once parts 1..n are all here, all of them when they don't join into
    the manifest's `files.events`. The session then answers 202 with them in `missing_event_parts`.
    After [MAX_EVENT_RESETS] resets the phone's own parts are what's wrong, so it gets the error instead
    (409 `session_conflict` or `events_digest_mismatch`). Returns {part: object key}."""
    if row["manifest"] is None or row["state"] != "receiving":
        return {}
    n = row["events_parts"]
    bad = {x for x in parts if x > n}
    reason = "more event parts are stored than the manifest declares"
    if not bad and parts == set(range(1, n + 1)) and n > 0 and await verified_events(conn, request, row) is None:
        bad, reason = set(parts), "the stored event parts don't join into the manifest's files.events digest"
    if not bad:
        return {}
    if row["event_resets"] >= MAX_EVENT_RESETS:
        code = "session_conflict" if any(x > n for x in bad) else "events_digest_mismatch"
        raise ApiError(409, code, f"{reason}, after {MAX_EVENT_RESETS} requests for them again")
    rows = await (await conn.execute(
        "DELETE FROM app.session_events_part WHERE session_id = %s AND part = ANY(%s) RETURNING part, sha256, object_key",
        (row["id"], sorted(bad)))).fetchall()
    if len(rows) != len(bad):  # the restrictive policy refused one: never expected, so stop here
        raise ApiError(409, "events_digest_mismatch", "a stored event part differs from the manifest and can't be replaced")
    await conn.execute("UPDATE app.session SET event_resets = event_resets + 1 WHERE id = %s", (row["id"],))
    await audit.record(conn, p.org_id, str(p.user_id), "session.event_parts_dropped", row["id"],
                       {"reason": reason, "reset": row["event_resets"] + 1,
                        "parts": [{"part": r["part"], "sha256": bytes(r["sha256"]).hex()}
                                  for r in sorted(rows, key=lambda r: r["part"])]}, rid)
    return {r["part"]: r["object_key"] for r in rows}


async def delete_chunks(conn, p: Principal, row, bad: dict[int, bytes], encryption: dict[int, bool], rid: str,
                        reason: str) -> dict[int, str]:
    if not bad:
        return {}
    rows = await (await conn.execute(
        "DELETE FROM app.audio_chunk WHERE session_id = %s AND seq = ANY(%s) RETURNING seq, sha256, object_key",
        (row["id"], list(bad)))).fetchall()
    gone = {r["seq"]: r["object_key"] for r in rows if bytes(r["sha256"]) == bad[r["seq"]]}
    if len(gone) != len(bad):  # the restrictive policy refused one: never expected, so stop here
        raise ApiError(409, "chunk_digest_mismatch", "a stored chunk differs from the manifest and can't be replaced")
    await audit.record(conn, p.org_id, str(p.user_id), "session.chunks_dropped", row["id"],
                       {"reason": reason, "chunks": [{"seq": s, "sha256": bad[s].hex(), "encrypted": encryption[s]}
                                                     for s in sorted(bad)]}, rid)
    return gone


async def check_upload_key(conn, kid: str) -> None:
    """The manifest's `enc` names one of the caller's org's upload keys (RLS scopes the table)."""
    if await (await conn.execute("SELECT 1 FROM app.upload_key WHERE kid = %s", (kid,))).fetchone() is None:
        raise ApiError(422, "schema_invalid_fields", f"enc.kid {kid} is not an upload key of this org")


async def check_manifest_signature(conn, device_id, body: FinalizeBody) -> None:
    """10 §6.4: the manifest is signed by the device that recorded the session, with its enrolled key."""
    dev = await (await conn.execute("SELECT public_key FROM app.device WHERE id = %s", (device_id,))).fetchone()
    try:
        verify_manifest(bytes(dev["public_key"]) if dev and dev["public_key"] else None, body.manifest_jws,
                        body.manifest)
    except SignatureError as e:
        raise ApiError(422, "manifest_signature_invalid",
                       f"manifest_jws is not this session's device signature over the manifest: {e}") from e


# ---- DELETE /sessions/{sid} ------------------------------------------------------------------


@router.delete("/sessions/{sid}", operation_id="cancelSession")
async def cancel_session(sid: Sid, request: Request, p: Principal = Depends(require(UPLOAD, READ)),
                         database: Database = Depends(db), objects: ObjectStore = Depends(store)):
    """The worker cancelled the recording ("cancel recording", Trash) after some of it had already
    uploaded: the session is abandoned, so nothing more is accepted for it, and every object stored for
    it is deleted. Only before it is finalized; an urgent session is withdrawn through its report
    instead, because dispatch may already be acting on it. A repeat deletes again and answers the same."""
    async with database.as_principal(p, request.state.request_id) as conn:
        row = await load_session(conn, p, sid, own=True, lock=True)
        if row["state"] != "abandoned":
            if row["urgent_hint"]:
                raise ApiError(409, "invalid_transition", "an urgent session is withdrawn through its report")
            if row["state"] != "receiving" or row["manifest"] is not None:
                raise ApiError(409, "invalid_transition", f"session is {row['state']} and can't be cancelled")
            await conn.execute("UPDATE app.session SET state = 'abandoned' WHERE id = %s", (sid,))
            await audit.record(conn, p.org_id, str(p.user_id), "session.cancelled", sid,
                               {"chunks": len(await stored_chunks(conn, sid))}, request.state.request_id)
    # After the commit: from here on no upload is accepted, so nothing lands after the delete.
    await objects.delete_prefix(object_prefix(p, sid))
    return JSONResponse({"status": "cancelled"}, status_code=200)


# ---- POST /sessions/{sid}/discard ------------------------------------------------------------


class DiscardBody(BaseModel):
    model_config = ConfigDict(extra="forbid")
    manifest: dict[str, Any]
    manifest_jws: Annotated[str, Field(min_length=1, max_length=4096)]


@router.post("/sessions/{sid}/discard", operation_id="discardSession")
async def discard_session(sid: Sid, request: Request, p: Principal = Depends(require(UPLOAD, READ)),
                          database: Database = Depends(db), objects: ObjectStore = Depends(store)):
    """The worker trashed a Session the phone had already sealed. The signed manifest says which seq of
    the device's seal sequence it was, so the server records it as discarded rather than missing; if the
    Session was opened here, it is cancelled as `DELETE /sessions/{sid}` would. Repeats answer the same."""
    raw = await read_json(request, 512 * 1024)
    try:
        body = DiscardBody.model_validate(raw)
    except ValidationError as e:
        raise ApiError(400, "invalid_request", "body is not a valid discard request", errors=validation_errors(e)) from e
    try:
        manifest = SessionManifest.model_validate(body.manifest)
        manifest_sha = hashlib.sha256(jcs(body.manifest)).digest()
    except ValidationError as e:
        raise ApiError(422, "schema_invalid_fields", "manifest is not a valid sealed manifest",
                       errors=validation_errors(e, "/manifest")) from e
    except ValueError as e:
        raise ApiError(422, "schema_invalid_fields", str(e)) from e
    if manifest.session_id != sid:
        raise ApiError(422, "schema_invalid_fields", "manifest.session_id must equal the path id")
    if manifest.user_id != p.sub:
        raise ApiError(422, "schema_invalid_fields", "manifest.user_id must be the caller's subject")
    if manifest.seal is None:
        raise ApiError(422, "schema_invalid_fields", "only a sealed manifest (with seal) is discarded; "
                       "cancel an unsealed session with DELETE")
    rid = request.state.request_id
    try:
        opened = await discard_tx(database, p, sid, manifest, body, manifest_sha, rid)
    except SealConflict as e:
        await audit_seal_conflict(database, p, e, sid, rid)
        raise
    if opened:  # after the commit, as for a cancel
        await objects.delete_prefix(object_prefix(p, sid))
    return JSONResponse({"status": "discarded"}, status_code=200)


async def discard_tx(database: Database, p: Principal, sid: str, manifest: SessionManifest, body: DiscardBody,
                     sha: bytes, rid: str) -> bool:
    """Records the discard; True when the session exists here (its objects are then deleted)."""
    async with database.as_principal(p, rid) as conn:
        try:
            device_id = UUID(manifest.device.device_id)
        except ValueError:
            raise not_found("no such device") from None
        dev = await (await conn.execute("SELECT user_id, revoked_at FROM app.device WHERE id = %s",
                                        (device_id,))).fetchone()
        if dev is None or dev["user_id"] != p.user_id or dev["revoked_at"] is not None:
            raise not_found("no such device")
        await check_manifest_signature(conn, device_id, body)
        row = await (await conn.execute("SELECT * FROM app.session WHERE id = %s FOR UPDATE", (sid,))).fetchone()
        if row is not None and row["user_id"] != p.user_id:
            raise not_found("no such session")
        changed = False
        if row is not None and row["state"] != "abandoned":
            if row["device_id"] != device_id or open_conflicts(row["open_body"], dump(manifest)):
                raise ApiError(409, "session_conflict", "the manifest differs from the session open")
            if row["urgent_hint"]:
                raise ApiError(409, "invalid_transition", "an urgent session is withdrawn through its report")
            if row["state"] != "receiving":
                raise ApiError(409, "invalid_transition", f"session is {row['state']} and can't be discarded")
            if row["manifest"] is not None and bytes(row["manifest_sha256"]) != sha:
                raise ApiError(409, "session_conflict", "the session was finalized with another manifest")
            await conn.execute("UPDATE app.session SET state = 'abandoned' WHERE id = %s", (sid,))
            changed = True
        changed = await record_seal(conn, p, device_id, manifest, sha, "discarded", rid) or changed
        if changed:
            await audit.record(conn, p.org_id, str(p.user_id), "session.discarded", sid,
                               {"device_id": str(device_id), "seal_seq": manifest.seal.seq,
                                "opened": row is not None}, rid)
        return row is not None


# ---- GET /sessions/{sid}, GET /sessions/{sid}/result ------------------------------------------


@router.get("/sessions/{sid}", operation_id="getSession")
async def get_session(sid: Sid, request: Request, p: Principal = Depends(require(READ)),
                      database: Database = Depends(db)):
    async with database.as_principal(p, request.state.request_id) as conn:
        row = await load_session(conn, p, sid, own=False)
        return session_view(row, await stored_chunks(conn, sid), await stored_parts(conn, sid))


REVIEW_STATES = {"receiving", "queued", "processing", "processed", "failed"}


@router.get("/sessions/{sid}/result", operation_id="getSessionResult")
async def get_result(sid: Sid, request: Request, p: Principal = Depends(require(READ)),
                     database: Database = Depends(db)):
    """The review bundle once extraction has stored it (pipeline/jobs.py); until then "not ready, ask
    again", with any urgent placeholder. In development only (`FV_STUB_REPORTS`, plan 13 P7) the first fetch
    of a session with no result stores a canned fixture, chosen by `X-Stub-Fixture` or round robin."""
    catalog = request.app.state.fixtures
    headers = {}
    committed: tuple[str | None] | None = None  # the stored bundle's outcome, when this request stored it
    async with database.as_principal(p, request.state.request_id) as conn:
        row = await load_session(conn, p, sid, own=False)
        result = await stub_result(conn, sid)
        if result is None and catalog is not None:
            name = catalog.pick(request.headers.get(STUB_HEADER))
            bundle = catalog.bundle(name)
            if await create_stub_result(conn, row, name, bundle):
                committed = (bundle["session"].get("outcome"),)
            result = await stub_result(conn, sid)
        reports = await session_reports(conn, sid)
    if committed is not None:  # after the commit: a rolled-back result is never counted (T5.18)
        request.app.state.metrics.report_committed(row, committed[0], datetime.now(UTC))
    if result is not None:
        if result["source"].startswith("stub:"):
            headers[STUB_HEADER] = result["source"].removeprefix("stub:")
        session = {"id": sid, "state": "processed", "stage": None, "outcome": result["outcome"]}
        body = {"session": session, "transcript": result["transcript"], "reports": reports, "answer": result["answer"]}
        return JSONResponse(body, headers=headers)
    state = row["state"] if row["state"] in REVIEW_STATES else "failed"
    return {
        "session": {"id": row["id"], "state": state, "stage": row["stage"], "outcome": row["outcome"],
                    "poll_after_s": POLL_AFTER_S},
        "transcript": None, "reports": reports, "answer": None,
    }
