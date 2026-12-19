"""The session pipeline's jobs (plan 2.1–2.3). A session the phone has finished uploading is `queued`; then

    fv:transcribe (queue `stt`)      queued → processing/stt: audio → `app.session_transcript`
    fv:extract    (queue `extract`)  processing/extract → processed: transcript → fields → verifier → reports

Each stage commits its output, its `job_step` mark and the next job together (jobqueue.step), so a
redelivered job skips work already done. A stage that fails leaves the session `failed` with the stage
named, and a `pipeline_run` row saying why; the phone shows "couldn't process" and the audio is kept.

A safety hazard doesn't wait for the worker's review: the fault is filed and every map told in the same
transaction as the report (plan 2.2). The worker still reviews the report itself.
"""

from __future__ import annotations

import asyncio
import hashlib
import logging
import time
from typing import Any
from uuid import UUID

from fieldvoice_core.session import SessionOpen

from .. import audit, jobqueue
from ..db import Principal
from ..events import emit
from ..fastpath import classify
from ..report_store import create_result, latest_fix, placeholder_location
from . import verify
from .extract import ExtractorUnavailable, Extraction, RuleExtractor, Vocabulary, load_vocabulary, merge
from .stt import AudioError, Transcript, decode_flac

log = logging.getLogger(__name__)

REPORT_TYPE = "utility.field_report@1.0.0"
LABELS = {"hazard": "Hazard", "asset_type": "Asset type", "asset_id": "Asset", "circuit": "Circuit",
          "energized": "Energized", "customers_out": "Customers out", "materials": "Material"}


class StageFailed(Exception):
    pass


async def _fail(db, org_id, sid: str, stage: str, engine: str, error: str, started: float, audio_ms=None) -> None:
    async with db.tx(org_id) as conn:
        await conn.execute("UPDATE app.session SET state = 'failed', stage = %s WHERE id = %s AND state = 'processing'",
                           (stage, sid))
        await _run(conn, org_id, sid, stage, engine, started, audio_ms, error)
        await audit.record(conn, org_id, "system:pipeline", "session.pipeline_failed", sid, {"stage": stage, "error": error[:500]}, "")


async def _run(conn, org_id, sid, stage, engine, started, audio_ms, error=None) -> None:
    await conn.execute(
        """INSERT INTO app.pipeline_run (org_id, session_id, stage, engine, audio_ms, elapsed_ms, ok, error)
           VALUES (%s, %s, %s, %s, %s, %s, %s, %s)""",
        (org_id, sid, stage, engine[:200], audio_ms, int((time.monotonic() - started) * 1000), error is None,
         error[:2000] if error else None))


async def enqueue_transcribe(conn, org_id, sid: str) -> None:
    await jobqueue.enqueue(conn, "fv:transcribe", queue="stt", args={"org_id": str(org_id), "session_id": sid},
                           key=f"stt:{sid}")


# ---- stage 1: speech to text -------------------------------------------------------------------


async def boost_phrases(conn, org_id, vocab: Vocabulary) -> list[str]:
    """The org's words for speech recognition to favour: its lists (extract.Vocabulary.phrases) and the
    words workers corrected most (plan 2.4, `app.boost_term`), most useful first."""
    rows = await (await conn.execute(
        "SELECT term FROM app.boost_term WHERE org_id = %s ORDER BY weight DESC, term LIMIT 200", (org_id,))).fetchall()
    return [r["term"] for r in rows] + vocab.phrases()


async def chunk_audio(res, row: dict, chunks: list[dict]) -> list[bytes]:
    """The session's FLAC chunks in order; a hardened session's are opened through the unwrap service
    (10 §4.10), as the finalize test decrypt did."""
    data = [await res.store.get(c["object_key"]) for c in chunks]
    if not any(c["encrypted"] for c in chunks):
        return data
    from ..hardened import DecryptError, StreamingKey, decrypt_fve1, file_aad, info
    from ..sessions import _b64u

    if res.unwrapper is None:
        raise StageFailed("this worker has no unwrap service for hardened sessions (FV_UNWRAP_URL)")
    enc = row["manifest"]["enc"]
    files = {c["seq"]: c["file"] for c in row["manifest"]["audio"]["chunks"]}
    try:
        key = StreamingKey.from_keyset(await res.unwrapper.unwrap(enc["kid"], _b64u(enc["wrapped_dek"]), info(row["id"])))
        return [decrypt_fve1(key, d, file_aad(row["id"], files[c["seq"]])) if c["encrypted"] else d
                for c, d in zip(chunks, data)]
    except DecryptError as e:
        raise StageFailed(f"a chunk doesn't decrypt: {e}") from e


@jobqueue.tasks.task(name="transcribe", queue="stt")
async def transcribe(org_id: str, session_id: str) -> None:
    res = jobqueue.resources()
    if res.stt is None:
        raise RuntimeError("this worker has no speech model (FV_STT_MODEL_DIR)")
    org, sid, started = UUID(org_id), session_id, time.monotonic()
    async with res.db.tx(org) as conn:
        row = await (await conn.execute("SELECT * FROM app.session WHERE id = %s FOR UPDATE", (sid,))).fetchone()
        if row is None or row["state"] not in ("queued", "processing") or (row["stage"] not in (None, "stt")):
            return   # gone, done, or past this stage: a redelivery
        await conn.execute("UPDATE app.session SET state = 'processing', stage = 'stt' WHERE id = %s", (sid,))
        chunks = await (await conn.execute(
            "SELECT seq, object_key, encrypted FROM app.audio_chunk WHERE session_id = %s ORDER BY seq",
            (sid,))).fetchall()
        phrases = await boost_phrases(conn, org, await load_vocabulary(conn, org))
    try:
        pcm = decode_flac(await chunk_audio(res, row, chunks))
        t: Transcript = await asyncio.to_thread(res.stt.transcribe, pcm, phrases)
    except (AudioError, StageFailed) as e:
        await _fail(res.db, org, sid, "stt", res.stt.name, str(e), started)
        return
    async with res.db.tx(org) as conn:
        if not await jobqueue.step(conn, org, sid, "stt"):
            return
        await conn.execute(
            """INSERT INTO app.session_transcript (org_id, session_id, engine, body, text, hotwords, audio_ms)
               VALUES (%s, %s, %s, %s, %s, %s, %s)""",
            (org, sid, t.engine, _json(t.as_dict(f"trn_{sid}")), t.text, len(phrases), t.audio_ms))
        await conn.execute("UPDATE app.session SET stage = 'extract' WHERE id = %s", (sid,))
        await _run(conn, org, sid, "stt", t.engine, started, t.audio_ms)
        await jobqueue.enqueue(conn, "fv:extract", queue="extract", args={"org_id": org_id, "session_id": sid},
                               key=f"extract:{sid}")


def _json(v):
    from psycopg.types.json import Jsonb

    return Jsonb(v)


# ---- stage 2: extraction, verification, the report ---------------------------------------------


@jobqueue.tasks.task(name="extract", queue="extract")
async def extract(org_id: str, session_id: str) -> None:
    res = jobqueue.resources()
    org, sid, started = UUID(org_id), session_id, time.monotonic()
    async with res.db.tx(org) as conn:
        row = await (await conn.execute("SELECT * FROM app.session WHERE id = %s", (sid,))).fetchone()
        tr = await (await conn.execute("SELECT * FROM app.session_transcript WHERE session_id = %s", (sid,))).fetchone()
        if row is None or tr is None or row["state"] != "processing" or row["stage"] != "extract":
            return
        vocab = await load_vocabulary(conn, org)
        opened = SessionOpen.model_validate(row["open_body"])
        fix = await latest_fix(conn, row["device_id"], opened.boot, opened.start.mono_ns)
    text = tr["text"]
    rules = RuleExtractor().run(text, vocab)
    model, engine = None, "rules"
    if res.extractor is not None and text.strip():
        try:
            model = await res.extractor.extract(text, vocab)
            engine = f"rules+{res.extractor.name}"
        except ExtractorUnavailable as e:
            # The rules still make a report; the worker reviews it. Logged, and counted in pipeline_run.
            log.warning("session %s: %s; using the rules alone", sid, e)
            engine = f"rules ({res.extractor.name} unavailable)"
    ex = merge(rules, model)
    async with res.db.tx(org) as conn:
        if not await jobqueue.step(conn, org, sid, "extract"):
            return
        session = await (await conn.execute("SELECT * FROM app.session WHERE id = %s FOR UPDATE", (sid,))).fetchone()
        lon, lat = (fix["lon"], fix["lat"]) if fix else (None, None)
        known = await verify.lookup(conn, org, ex.fields.get("asset_id"), lon, lat)
        flags = verify.check(ex.fields, text, id_formats=vocab.id_formats, known=known)
        asset = known.get(verify.normalize_id(ex.fields["asset_id"])) if ex.fields.get("asset_id") else None
        bundle = build_bundle(session, tr["body"], ex, flags, asset, placeholder_location(fix), vocab)
        ids = await create_result(conn, session, f"pipeline:{tr['engine']}|{engine}", bundle)
        await conn.execute("UPDATE app.session SET state = 'processed', stage = NULL, outcome = %s WHERE id = %s",
                           (bundle["session"]["outcome"], sid))
        if ids:
            # The fast path's fault (plan 3.2) gets the hazard type; a safety hazard without one gets filed.
            if await classify(conn, session, ids[0], ex.fields.get("hazard"), ex.severity) is None \
                    and ex.safety and fix is not None:
                await file_safety_fault(conn, session, ex, ids[0], fix)
        await _run(conn, org, sid, "extract", engine, started, tr["audio_ms"])
        await emit(conn, org, "device", "session_result", user_id=session["user_id"], device_id=session["device_id"],
                   high=True)
        await emit(conn, org, "dashboard", "report")


async def file_safety_fault(conn, session: dict, ex: Extraction, report_id: str, fix: dict) -> None:
    """Plan 2.2: a safety hazard goes on every map now, as `reported` (unconfirmed), linked to its report."""
    from ..faults import file_flag

    p = Principal(session["org_id"], session["user_id"], ("field_worker",), frozenset(), "")
    await file_flag(conn, p, hazard_type=ex.fields.get("hazard") or "unclassified_hazard",
                    severity=ex.severity, lon=fix["lon"], lat=fix["lat"],
                    note=f"From a voice report, not yet reviewed: {ex.fields.get('summary', '')}"[:1000],
                    report_id=report_id, key=f"pipeline:{session['id']}",
                    request_sha256=hashlib.sha256(f"pipeline:{session['id']}".encode()).digest(), request_id="")


def build_bundle(session: dict, transcript: dict, ex: Extraction, flags: list[verify.Flag],
                 asset: verify.KnownAsset | None, location: dict, vocab: Vocabulary) -> dict[str, Any]:
    """The review bundle (schemas/review-bundle.schema.json) for one extracted report."""
    text = " ".join(s["text"] for s in transcript["segments"]).strip()
    if not text:
        return {"session": {"id": session["id"], "outcome": "empty"}, "transcript": transcript, "reports": [],
                "answer": None}
    fields = dict(ex.fields)
    if asset is not None:
        fields["asset_id"], fields["asset_ref"] = asset.external_id, asset.id
    fields["verification"] = {"ok": not flags, "flags": [f.as_dict() for f in flags]}
    fields["extractor"] = ex.source
    flagged = {f.field.split("/")[1] for f in flags}
    hazard = next((h for h in vocab.hazards if h.code == fields.get("hazard")), None)
    slots = []
    for key in ("hazard", "asset_type", "asset_id", "circuit", "energized", "customers_out"):
        if fields.get(key) in (None, ""):
            continue
        display = hazard.name if key == "hazard" and hazard else str(fields[key])
        slots.append(_slot(key, LABELS[key], display, key in flagged, ex.evidence.get(key), transcript))
    for i, m in enumerate(fields.get("materials") or []):
        qty = f"{m['quantity']:g} " if "quantity" in m else ""
        slots.append(_slot(f"materials/{i}", LABELS["materials"], f"{qty}{m['name']}".strip(), "materials" in flagged,
                           ex.evidence.get(f"materials/{i}"), transcript))
    urgent = ex.safety or session["urgent_hint"]
    if flags:
        policy = {"kind": "explicit", "offer_escalation": urgent}
    elif urgent:
        policy = {"kind": "explicit", "offer_escalation": True}
    else:
        policy = {"kind": "implicit", "undo_seconds": 5}
    report = {
        "id": "", "version": 1, "type": REPORT_TYPE, "severity": ex.severity, "urgent": urgent,
        "review_state": "pending_review" if flags else "machine_draft",
        "auto_accept_eligible": not flags and not urgent,
        "title": hazard.name if hazard else "Field report",
        "fields": fields, "slots": slots, "location": location,
        "confidence": {"overall": 0.5 if flags else 0.85},
        "review_policy": policy,
        "spoken_summary": spoken_summary(fields, hazard.name if hazard else None, flags),
    }
    return {"session": {"id": session["id"], "outcome": "report"}, "transcript": transcript, "reports": [report],
            "answer": None}


def _slot(key, label, display, flagged, said, transcript) -> dict:
    out = {"key": key, "label": label, "display": display, "confidence": 0.4 if flagged else 0.9, "editable": True}
    if said:
        seg = next((s for s in transcript["segments"] if said.lower() in s["text"].lower()), None)
        if seg is not None:
            out["evidence"] = {"text": said, "start_ms": seg["start_ms"], "end_ms": seg["end_ms"]}
    return out


def spoken_summary(fields: dict, hazard: str | None, flags: list[verify.Flag]) -> str:
    """Read back to the worker (plain text, en-US): what was understood, then what to check."""
    parts = [hazard or "Report"]
    if fields.get("asset_id"):
        parts[0] += f" at {fields.get('asset_type') or 'asset'} {fields['asset_id']}"
    mats = [f"{m['quantity']:g} {m['name']}" if "quantity" in m else m["name"] for m in fields.get("materials") or []]
    if mats:
        parts.append("Materials: " + ", ".join(mats))
    if fields.get("safety_hazard"):
        parts.append("Marked as a safety hazard; crews are being alerted")
    checks = sorted({LABELS.get(f.field.split("/")[1], f.field) for f in flags})
    if checks:
        parts.append("Please check: " + ", ".join(c.lower() for c in checks))
    return ". ".join(parts) + "."
