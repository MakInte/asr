"""The scouter checks the transcript before the report is made (Rscribe plan T7.5, D2; migration 0039).

* `GET /sessions/{sid}/transcript`: what speech recognition heard, word by word with its confidence, the
  scouter's checked version once there is one, and where the check stands.
* `POST /sessions/{sid}/submit`: the checked text (as word edits against the machine transcript, and the
  result), and the photos to keep. Extraction then runs on the checked text (pipeline/jobs.py). For an
  urgent session, already extracted, the report is re-extracted from it.

The (machine, checked) pair is also the session's transcript correction, so every check feeds the word
error rate and the boost list (plan 2.4) without a separate step.
"""

from __future__ import annotations

from typing import Annotated, Any

from fastapi import APIRouter, Depends, Path, Request
from fastapi.responses import JSONResponse
from psycopg.types.json import Jsonb
from pydantic import BaseModel, ConfigDict, Field

from . import audit, embed, feed
from .auth import READ
from .db import Database, Principal
from .deps import db, require
from .events import emit
from .pipeline import accuracy
from .pipeline.jobs import enqueue_reextract, start_extract
from .problems import ApiError
from .reports import IdemKey, parse, request_hash
from .scouterstate import transcript_done
from .sessions import ULID_RE, iso, load_session, read_json

router = APIRouter(tags=["sessions"])

Sid = Annotated[str, Path(pattern=r"^[0-9A-HJKMNP-TV-Z]{26}$")]
#: Words the model was less sure of than this are underlined on the phone. Parakeet and the streaming
#: models put most clearly spoken words above 0.9 and most misheard ones below 0.6 (tests/test_stt.py).
LOW_CONFIDENCE = 0.6


class WordEdit(BaseModel):
    model_config = ConfigDict(extra="forbid")
    segment: int = Field(ge=0)
    from_word: int = Field(ge=0)
    to_word: int = Field(ge=0)
    text: str = Field(max_length=2000)


class SubmitBody(BaseModel):
    model_config = ConfigDict(extra="forbid")
    verified_text: str = Field(max_length=100_000)
    word_edits: list[WordEdit] = Field(default_factory=list, max_length=500)
    photo_ids: list[Annotated[str, Field(pattern=ULID_RE)]] = Field(default_factory=list, max_length=20)


def status_of(v) -> str:
    if v is None:
        return "not_required"
    if v["mode"] is None:
        return "awaiting" if v["due_at"] is not None else "pending_after"
    return "timed_out" if v["mode"] == "timeout" else "verified"


def view(session, tr, v) -> dict[str, Any]:
    return {
        "session_id": session["id"], "state": session["state"], "stage": session["stage"],
        "transcript": tr["body"], "verified": v["verified_body"] if v is not None else None,
        "verification": {
            "status": status_of(v), "due_at": iso(v["due_at"]) if v is not None else None,
            "mode": v["mode"] if v is not None else None,
            "submitted_at": iso(v["submitted_at"]) if v is not None else None,
            "photo_ids": list(v["photo_ids"]) if v is not None else [],
        },
        "low_confidence": LOW_CONFIDENCE,
    }


def apply_edits(machine: dict[str, Any], edits: list[WordEdit]) -> dict[str, Any]:
    """The machine transcript with `edits` applied, as the scouter's (kind `human`). Word indices are the
    machine segment's words (its text split on spaces); edits within a segment may not overlap. An edited
    segment loses its word timings, which no longer line up (as reports.apply_op's fix_words)."""
    segments = {s["idx"]: s for s in machine["segments"]}
    by_segment: dict[int, list[tuple[int, WordEdit]]] = {}
    for i, e in enumerate(edits):
        seg = segments.get(e.segment)
        if seg is None:
            raise _edit_error(i, "no such segment", "/segment")
        n = len(seg["text"].split())
        if not e.from_word <= e.to_word <= n:
            raise _edit_error(i, f"need from_word <= to_word <= {n}", "/to_word")
        if e.from_word == e.to_word and not e.text.strip():
            raise _edit_error(i, "an insertion needs text", "/text")
        by_segment.setdefault(e.segment, []).append((i, e))
    out = []
    for s in machine["segments"]:
        ours = sorted(by_segment.get(s["idx"], []), key=lambda ie: (ie[1].from_word, ie[1].to_word))
        for (_, a), (j, b) in zip(ours, ours[1:]):
            if b.from_word < a.to_word or (b.from_word == a.from_word):
                raise _edit_error(j, "edits in a segment may not overlap", "/from_word")
        words = s["text"].split()
        for _, e in reversed(ours):
            words[e.from_word:e.to_word] = e.text.split()
        seg = {k: v for k, v in s.items() if k != "words"} if ours else dict(s)
        seg["text"] = " ".join(words)
        out.append(seg)
    return {**machine, "id": machine["id"] + "_checked", "kind": "human", "segments": out}


def joined(transcript: dict[str, Any]) -> str:
    """The transcript's words, single-spaced: the phone splits segments on whitespace (T7.6), so a machine
    segment's stray spaces must not make an honest check a `verified_text_mismatch`."""
    return " ".join(" ".join(s["text"] for s in transcript["segments"] if s["text"]).split())


def _edit_error(i: int, message: str, field: str) -> ApiError:
    return ApiError(422, "schema_invalid_fields", message,
                    errors=[{"pointer": f"/word_edits/{i}{field}", "message": message}])


async def _rows(conn, sid: str):
    tr = await (await conn.execute("SELECT * FROM app.session_transcript WHERE session_id = %s", (sid,))).fetchone()
    v = await (await conn.execute("SELECT * FROM app.session_verification WHERE session_id = %s FOR UPDATE",
                                  (sid,))).fetchone()
    return tr, v


@router.get("/sessions/{sid}/transcript", operation_id="getSessionTranscript")
async def get_transcript(sid: Sid, request: Request, p: Principal = Depends(require(READ)),
                         database: Database = Depends(db)):
    async with database.as_principal(p, request.state.request_id) as conn:
        session = await load_session(conn, p, sid, own=False)
        tr = await (await conn.execute("SELECT * FROM app.session_transcript WHERE session_id = %s",
                                       (sid,))).fetchone()
        v = await (await conn.execute("SELECT * FROM app.session_verification WHERE session_id = %s",
                                      (sid,))).fetchone()
    if tr is None:
        raise ApiError(409, "not_transcribed", "speech recognition hasn't run on this session yet")
    return view(session, tr, v)


@router.post("/sessions/{sid}/submit", operation_id="submitSession")
async def submit(sid: Sid, request: Request, idem: IdemKey = None, p: Principal = Depends(require(READ)),
                 database: Database = Depends(db)):
    raw = await read_json(request, 512 * 1024)
    body: SubmitBody = parse(SubmitBody, raw)
    async with database.as_principal(p, request.state.request_id) as conn:
        session = await load_session(conn, p, sid, own=True, lock=True)
        out, replayed = await record_submission(conn, p, session, body, request_hash("submit", raw), idem,
                                                request.state.request_id)
    return JSONResponse(out, status_code=202, headers={"Idempotent-Replayed": "true"} if replayed else None)


async def record_submission(conn, p: Principal, session, body: SubmitBody, digest: bytes, idem: str | None,
                            request_id: str = "") -> tuple[dict[str, Any], bool]:
    """The scouter's check, in the caller's transaction (session row locked): stored, recorded as the
    transcript correction, and extraction queued. Returns the view and whether it was a replay."""
    sid = session["id"]
    tr, v = await _rows(conn, sid)
    if v is not None and v["mode"] is not None:
        same = v["request_sha256"] is not None and bytes(v["request_sha256"]) == digest
        if same and (idem is None or idem == v["idempotency_key"]):
            return view(session, tr, v), True
        if idem is not None and idem == v["idempotency_key"]:
            raise ApiError(422, "idempotency_key_reused", "this Idempotency-Key was used with another body")
        if v["mode"] == "timeout":
            raise ApiError(409, "verify_timed_out",
                           "the transcript was used as heard after the wait ran out; correct the report instead")
        raise ApiError(409, "already_verified", "this transcript was already checked")
    waiting = v is not None and tr is not None and session["state"] in ("processing", "processed") and (
        v["due_at"] is None or (session["state"] == "processing" and session["stage"] == "verify"))
    if not waiting:
        raise ApiError(409, "not_awaiting_verify", "nothing waits for a check on this session")
    checked = apply_edits(tr["body"], body.word_edits)
    text = joined(checked)
    if " ".join(body.verified_text.split()) != text:
        raise ApiError(422, "verified_text_mismatch",
                       "verified_text is not the machine transcript with word_edits applied", extra={"expected": text})
    await check_photos(conn, p, sid, body.photo_ids)
    mode = "scouter" if v["due_at"] is not None else "urgent_after"
    v = await (await conn.execute(
        """UPDATE app.session_verification SET mode = %s, verified_text = %s, verified_body = %s,
               word_edits = %s, photo_ids = %s, submitted_at = now(), submitted_by = %s,
               idempotency_key = %s, request_sha256 = %s
           WHERE session_id = %s RETURNING *""",
        (mode, text, Jsonb(checked), Jsonb([e.model_dump() for e in body.word_edits]), body.photo_ids,
         p.user_id, idem, digest, sid))).fetchone()
    errors, ref_words = await record_correction(conn, p, sid, tr, text)
    if mode == "scouter":
        await start_extract(conn, p.org_id, sid)
    else:   # urgent: the report exists (or is about to); make it again from the checked words
        await conn.execute("UPDATE app.session_result SET transcript = %s WHERE session_id = %s", (Jsonb(checked), sid))
        await enqueue_reextract(conn, p.org_id, sid, p.user_id, "verify")
        await embed.enqueue(conn, p.org_id, "transcript", sid)
    session = await (await conn.execute("SELECT * FROM app.session WHERE id = %s", (sid,))).fetchone()
    await transcript_done(conn, p.org_id, session["user_id"], sid, "verified")   # T7.11
    await audit.record(conn, p.org_id, str(p.user_id), "session.verified", sid,
                       {"mode": mode, "edits": len(body.word_edits), "errors": errors, "ref_words": ref_words,
                        "photos": len(body.photo_ids)}, request_id)
    await emit(conn, p.org_id, "dashboard", "transcript_verified")
    await feed.transcript_verified(conn, p.org_id, sid, session["user_id"], mode=mode, edits=len(body.word_edits),
                                   photos=len(body.photo_ids))   # T7.14
    return view(session, tr, v), False


async def check_photos(conn, p: Principal, sid: str, photo_ids: list[str]) -> None:
    """The scouter's own photos of this session (T7.7 uploads them with its id)."""
    if not photo_ids:
        return
    rows = await (await conn.execute(
        "SELECT id FROM app.photo WHERE id = ANY(%s) AND session_id = %s AND uploaded_by = %s",
        (photo_ids, sid, p.user_id))).fetchall()
    unknown = sorted(set(photo_ids) - {r["id"] for r in rows})
    if unknown:
        raise ApiError(422, "unknown_photo", "these photos aren't yours from this session",
                       errors=[{"pointer": f"/photo_ids/{photo_ids.index(u)}", "message": "unknown photo"}
                               for u in unknown])


async def record_correction(conn, p: Principal, sid: str, tr, text: str) -> tuple[int, int]:
    """The check as the session's transcript correction (plan 2.4): WER and the boost list learn from it,
    unchanged words included, so a clean transcript counts as one."""
    await conn.execute(
        """INSERT INTO app.transcript_correction (org_id, session_id, engine, machine, corrected, corrected_by)
           VALUES (%s, %s, %s, %s, %s, %s)
           ON CONFLICT (org_id, session_id) DO UPDATE SET corrected = EXCLUDED.corrected,
               corrected_by = EXCLUDED.corrected_by, updated_at = now()""",
        (p.org_id, sid, tr["engine"], tr["text"], text, p.user_id))
    return accuracy.wer(text, tr["text"])
