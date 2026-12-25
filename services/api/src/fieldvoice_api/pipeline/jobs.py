"""The session pipeline's jobs (plan 2.1–2.3, Rscribe T7.5). A session the phone has finished uploading is
`queued`; then

    fv:transcribe     (queue `stt`)      queued → processing/stt: audio → `app.session_transcript`
                                         → processing/verify: waits for the scouter's check (T7.5), or
                                         → processing/extract at once (urgent, a safety hazard heard,
                                           silence, or an org with `verify_required` off)
    POST /submit      (verification.py)  processing/verify → processing/extract, on the checked text
    fv:verify_timeout (queue `ingest`)   processing/verify → processing/extract after `verify_timeout_min`,
                                         on the text as heard; the report says `unverified`
    fv:extract        (queue `extract`)  processing/extract → processed: transcript → fields → verifier → reports
    fv:reextract      (queue `extract`)  a processed report again, after its transcript changed: an urgent
                                         session's late check, or a `fix_words` revision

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
from datetime import UTC, datetime, timedelta
from typing import Any
from uuid import UUID

from fieldvoice_core.session import SessionOpen

from .. import audit, clouds, config, jobqueue
from ..db import Principal
from ..events import emit
from ..fastpath import classify
from ..report_store import SEVERITY_RANK, create_result, render
from . import verify
from .extract import ExtractorUnavailable, Extraction, RuleExtractor, Vocabulary, load_vocabulary, merge
from .stt import AudioError, Transcript, decode_flac

log = logging.getLogger(__name__)

REPORT_TYPE = "utility.field_report@1.0.0"
LABELS = {"hazard": "Hazard", "asset_type": "Asset type", "asset_id": "Asset", "circuit": "Circuit",
          "energized": "Energized", "customers_out": "Customers out", "materials": "Material",
          "road_access": "Road", "crew_type_needed": "Crew needed", "equipment_needed": "Equipment",
          "notes_for_others": "Note for the crew"}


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


async def start_extract(conn, org_id, sid: str) -> None:
    """processing/<anything> → processing/extract, with its job, in the caller's transaction."""
    await conn.execute("UPDATE app.session SET stage = 'extract' WHERE id = %s", (sid,))
    await jobqueue.enqueue(conn, "fv:extract", queue="extract", args={"org_id": str(org_id), "session_id": sid},
                           key=f"extract:{sid}")


async def enqueue_reextract(conn, org_id, sid: str, actor, cause: str, at=None) -> None:
    """Re-extract a processed session's report from its current transcript (T7.5). `cause` names what
    changed it (a revision id, or `verify`); one run per cause."""
    await jobqueue.enqueue(conn, "fv:reextract", queue="extract", at=at,
                           args={"org_id": str(org_id), "session_id": sid, "actor": str(actor), "cause": cause},
                           key=f"reextract:{sid}:{cause}"[:200])


async def session_settings(conn, session: dict) -> dict[str, Any]:
    """The session's worker's effective settings on that device (config.py layers)."""
    wfs = await config._work_functions(conn, session["org_id"], session["user_id"])
    layers = await config.layers_for(conn, session["org_id"], user_id=session["user_id"],
                                     device_id=session["device_id"], work_functions=wfs)
    return config.merge(layers).settings


async def route_transcript(conn, session: dict, text: str, vocab: Vocabulary) -> str:
    """After speech to text (T7.5, D2): wait for the scouter's check, or extract now. Returns the stage.

    Extracted at once, with the check afterwards: an urgent session, or one whose words the rules already
    read as a safety hazard (it goes on every map now, plan 2.2). Extracted at once with no check: silence
    (nothing to check) and orgs that turned `verify_required` off. Otherwise the session waits at stage
    `verify` until the scouter submits or `verify_timeout_min` passes."""
    org, sid = session["org_id"], session["id"]
    eff = await session_settings(conn, session)
    if not eff["verify_required"] or not text.strip():
        await start_extract(conn, org, sid)
        return "extract"
    if session["urgent_hint"] or session["urgent"] or RuleExtractor().run(text, vocab).safety:
        await conn.execute(
            "INSERT INTO app.session_verification (org_id, session_id, user_id) VALUES (%s, %s, %s)",
            (org, sid, session["user_id"]))
        await start_extract(conn, org, sid)
        await emit(conn, org, "device", "transcript_ready", user_id=session["user_id"], device_id=session["device_id"])
        return "extract"
    due = (await (await conn.execute(
        """INSERT INTO app.session_verification (org_id, session_id, user_id, due_at)
           VALUES (%s, %s, %s, now() + make_interval(mins => %s)) RETURNING due_at""",
        (org, sid, session["user_id"], eff["verify_timeout_min"]))).fetchone())["due_at"]
    await conn.execute("UPDATE app.session SET stage = 'verify' WHERE id = %s", (sid,))
    await jobqueue.enqueue(conn, "fv:verify_timeout", queue="ingest", at=due,
                           args={"org_id": str(org), "session_id": sid}, key=f"verify-timeout:{sid}")
    from ..scouterstate import transcript_waiting

    await transcript_waiting(conn, org, session["user_id"], sid)   # T7.11: an available scouter is now verifying
    await emit(conn, org, "device", "transcript_ready", user_id=session["user_id"], device_id=session["device_id"],
               high=True)
    return "verify"


# ---- stage 1: speech to text -------------------------------------------------------------------


# Rscribe T7.10: the product's own name, which recordings start with ("okay Rscribe", the wake phrase). It is said
# "are scribe", and without the boost the model writes "our scribe"; with it, mostly "rscribe" (macOS voices, Parakeet v2).
PRODUCT_TERMS = ("Rscribe",)


async def boost_phrases(conn, org_id, vocab: Vocabulary) -> list[str]:
    """The words for speech recognition to favour: the product's name, the org's lists (extract.Vocabulary.phrases)
    and the words workers corrected most (plan 2.4, `app.boost_term`), most useful first."""
    rows = await (await conn.execute(
        "SELECT term FROM app.boost_term WHERE org_id = %s ORDER BY weight DESC, term LIMIT 200", (org_id,))).fetchall()
    return [*PRODUCT_TERMS, *(r["term"] for r in rows), *vocab.phrases()]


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
        vocab = await load_vocabulary(conn, org)
        phrases = await boost_phrases(conn, org, vocab)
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
        await _run(conn, org, sid, "stt", t.engine, started, t.audio_ms)
        now = await (await conn.execute("SELECT * FROM app.session WHERE id = %s FOR UPDATE", (sid,))).fetchone()
        if now["state"] == "processing":   # not abandoned while it was being transcribed
            await route_transcript(conn, now, t.text, vocab)


@jobqueue.tasks.task(name="verify_timeout", queue="ingest")
async def verify_timeout(org_id: str, session_id: str) -> None:
    """No check by `due_at` (T7.5): extract from the text as heard; the report says `unverified`. Nothing
    if the scouter submitted first, or the session was abandoned meanwhile."""
    res = jobqueue.resources()
    org, sid = UUID(org_id), session_id
    async with res.db.tx(org) as conn:
        s = await (await conn.execute("SELECT * FROM app.session WHERE id = %s FOR UPDATE", (sid,))).fetchone()
        if s is None or s["state"] != "processing" or s["stage"] != "verify":
            return
        v = await (await conn.execute(
            "SELECT *, due_at > now() AS early FROM app.session_verification WHERE session_id = %s FOR UPDATE",
            (sid,))).fetchone()
        if v is None or v["submitted_at"] is not None:
            return
        if v["early"]:   # run before its time (a clock step, a manual run): come back when it is due
            await jobqueue.enqueue(conn, "fv:verify_timeout", queue="ingest", at=v["due_at"],
                                   args={"org_id": org_id, "session_id": sid}, key=f"verify-timeout:{sid}:{v['due_at'].isoformat()}")
            return
        await conn.execute(
            "UPDATE app.session_verification SET mode = 'timeout', submitted_at = now() WHERE session_id = %s", (sid,))
        await start_extract(conn, org, sid)
        from ..scouterstate import transcript_done

        await transcript_done(conn, org, s["user_id"], sid, "verify_timed_out")
        await audit.record(conn, org, "system:pipeline", "session.verify_timed_out", sid,
                           {"due_at": v["due_at"].isoformat()}, "")


def _json(v):
    from psycopg.types.json import Jsonb

    return Jsonb(v)


# ---- stage 2: extraction, verification, the report ---------------------------------------------


async def spoken_assets(conn, sid: str) -> list[str]:
    """Rscribe T8.5: the asset ids the phone's keyword spotter heard in the report ("pole 4417", its
    `voice_command` events), normalized, first said first. The phone listens only for register assets near
    the scouter, so these are names the register knows."""
    rows = await (await conn.execute(
        "SELECT payload->>'value' AS v FROM app.context_event WHERE session_id = %s AND kind = 'voice_command' "
        "AND payload->>'command' = 'asset' AND payload->>'value' IS NOT NULL ORDER BY t_mono_ns", (sid,))).fetchall()
    return list(dict.fromkeys(verify.normalize_id(r["v"]) for r in rows if r["v"]))


async def hint_asset(conn, org, fields: dict, heard: list[str], lon, lat) -> None:
    """Rscribe T8.5: when the words gave no asset, the one the phone heard is the report's, preferring one
    the register knows (its id as the register spells it, and its type when none was said). What the
    extraction found stays: the transcript is the fuller hearing."""
    if fields.get("asset_id") or not heard:
        return
    for h in heard:
        found = (await verify.lookup(conn, org, h, lon, lat)).get(h)
        if found is not None:
            fields["asset_id"] = found.external_id
            if not fields.get("asset_type"):
                fields["asset_type"] = found.asset_type
            return
    fields["asset_id"] = heard[0]


@jobqueue.tasks.task(name="extract", queue="extract")
async def extract(org_id: str, session_id: str) -> None:
    res = jobqueue.resources()
    org, sid, started = UUID(org_id), session_id, time.monotonic()
    async with res.db.tx(org) as conn:
        row = await (await conn.execute("SELECT * FROM app.session WHERE id = %s", (sid,))).fetchone()
        tr = await (await conn.execute("SELECT * FROM app.session_transcript WHERE session_id = %s", (sid,))).fetchone()
        if row is None or tr is None or row["state"] != "processing" or row["stage"] != "extract":
            return
        v = await (await conn.execute("SELECT * FROM app.session_verification WHERE session_id = %s",
                                      (sid,))).fetchone()
        vocab = await load_vocabulary(conn, org)
        opened = SessionOpen.model_validate(row["open_body"])
        track = await clouds.trail(conn, row["device_id"], opened.boot, opened.start.mono_ns)
    fix = clouds.frame(track, opened.start.mono_ns)
    text, body, checked = checked_transcript(tr, v)
    ex, engine = await run_extractors(res, sid, text, vocab)
    async with res.db.tx(org) as conn:
        if not await jobqueue.step(conn, org, sid, "extract"):
            return
        session = await (await conn.execute("SELECT * FROM app.session WHERE id = %s FOR UPDATE", (sid,))).fetchone()
        lon, lat = (fix.lon, fix.lat) if fix else (None, None)
        heard = await spoken_assets(conn, sid)
        await hint_asset(conn, org, ex.fields, heard, lon, lat)
        known = await verify.lookup(conn, org, ex.fields.get("asset_id"), lon, lat)
        flags = verify.check(ex.fields, text, id_formats=vocab.id_formats, known=known, heard=set(heard))
        asset = known.get(verify.normalize_id(ex.fields["asset_id"])) if ex.fields.get("asset_id") else None
        # T7.29: the trail and what the scouter said about distance shape the location.
        location = clouds.resolve(track, opened.start.mono_ns, ex.fields.get("location_phrases") or ())
        bundle = build_bundle(session, body, ex, flags, asset, location, vocab, checked)
        ids = await create_result(conn, session, f"pipeline:{tr['engine']}|{engine}", bundle)
        await conn.execute("UPDATE app.session SET state = 'processed', stage = NULL, outcome = %s WHERE id = %s",
                           (bundle["session"]["outcome"], sid))
        if ids:
            # The fast path's fault (plan 3.2) gets the hazard type; a safety hazard without one gets filed.
            if await classify(conn, session, ids[0], ex.fields.get("hazard"), ex.severity) is None \
                    and ex.safety and location.get("point") is not None:
                await file_safety_fault(conn, session, ex, ids[0], location["point"]["coordinates"])
            if checked == "verified" and bundle["reports"][0]["auto_accept_eligible"]:
                await accept_checked(conn, session, ids[0])
        await _run(conn, org, sid, "extract", engine, started, tr["audio_ms"])
        await emit(conn, org, "device", "session_result", user_id=session["user_id"], device_id=session["device_id"],
                   high=True)
        await emit(conn, org, "dashboard", "report")


@jobqueue.tasks.task(name="reextract", queue="extract")
async def reextract(org_id: str, session_id: str, actor: str, cause: str) -> None:
    """The session's report again, from its transcript as it now stands (T7.5): after an urgent session's
    late check (`cause` `verify`), or a `fix_words` revision (`cause` the revision id). Applied as a revision
    by `actor`, who changed the words. What a person set stays: fields set by `set_field`, the title they
    gave, the type they chose, a severity above the new one (the AI may raise it, never lower it, 09 R5)
    and their review. One run per cause. Nothing for a stub result or an empty one."""
    res = jobqueue.resources()
    org, sid, started = UUID(org_id), session_id, time.monotonic()
    async with res.db.tx(org) as conn:
        session = await (await conn.execute("SELECT * FROM app.session WHERE id = %s", (sid,))).fetchone()
        result = await (await conn.execute("SELECT * FROM app.session_result WHERE session_id = %s", (sid,))).fetchone()
        if session is not None and session["state"] == "processing" and result is None:
            # The first extraction hasn't committed yet. It may have read the transcript before the change, so
            # look again in a while (a failed session ends this: it is no longer `processing`).
            await enqueue_reextract(conn, org, sid, actor, cause, at=datetime.now(UTC) + timedelta(seconds=30))
            return
        if session is None or result is None or not result["source"].startswith("pipeline:") or not result["transcript"]:
            return
        v = await (await conn.execute("SELECT * FROM app.session_verification WHERE session_id = %s",
                                      (sid,))).fetchone()
        vocab = await load_vocabulary(conn, org)
        opened = SessionOpen.model_validate(session["open_body"])
        track = await clouds.trail(conn, session["device_id"], opened.boot, opened.start.mono_ns)
    fix = clouds.frame(track, opened.start.mono_ns)
    transcript = result["transcript"]
    text = " ".join(s_["text"] for s_ in transcript["segments"] if s_["text"]).strip()
    ex, engine = await run_extractors(res, sid, text, vocab)
    async with res.db.tx(org) as conn:
        if not await jobqueue.step(conn, org, f"{sid}:{cause}", "reextract"):
            return
        row = await (await conn.execute(
            "SELECT * FROM app.report WHERE session_id = %s AND NOT placeholder ORDER BY ord, created_at LIMIT 1 FOR UPDATE",
            (sid,))).fetchone()
        if row is None or row["review_state"] == "withdrawn":
            return
        kept = await person_set(conn, row["id"])
        current = render(row)
        for key in kept - {"title"}:
            if key in current["fields"]:
                ex.fields[key] = current["fields"][key]
            else:
                ex.fields.pop(key, None)
        lon, lat = (fix.lon, fix.lat) if fix else (None, None)
        heard = await spoken_assets(conn, sid)
        if "asset_id" not in kept:
            await hint_asset(conn, org, ex.fields, heard, lon, lat)
        known = await verify.lookup(conn, org, ex.fields.get("asset_id"), lon, lat)
        flags = [f for f in verify.check(ex.fields, text, id_formats=vocab.id_formats, known=known, heard=set(heard))
                 if f.field.split("/")[1] not in kept]
        asset = known.get(verify.normalize_id(ex.fields["asset_id"])) if ex.fields.get("asset_id") else None
        checked = "verified" if v is not None and v["mode"] in ("scouter", "urgent_after") else (
            current.get("transcript_verification"))
        # T7.29: new words may say a new distance; a place the scouter or a reviewer set stays.
        location = current["location"] if row["location_review"] == "user_set" else clouds.resolve(
            track, opened.start.mono_ns, ex.fields.get("location_phrases") or ())
        new = build_bundle(session, transcript, ex, flags, asset, location, vocab, checked)["reports"]
        if not new:
            return
        fresh = new[0]
        body = {k: v_ for k, v_ in current.items() if k not in ("id", "version", "type", "severity", "urgent",
                                                                 "review_state")}
        for key in ("fields", "slots", "confidence", "spoken_summary", "auto_accept_eligible"):
            body[key] = fresh[key]
        if checked is not None:
            body["transcript_verification"] = checked
        if "title" not in kept:
            body["title"] = fresh["title"]
        severity = max(row["severity"], fresh["severity"], key=SEVERITY_RANK.get)
        state = "pending_review" if flags and row["review_state"] == "machine_draft" else row["review_state"]
        raw = {"rerun": "extract", "cause": cause, "engine": engine}
        from ..reports import save

        p = Principal(org, UUID(actor), ("field_worker",), frozenset(), "")
        await save(conn, p, row, kind="revision", raw=raw, key=f"rerun:{cause}"[:64], before=current,
                   digest=hashlib.sha256(f"rerun:{sid}:{cause}".encode()).digest(),
                   body=body, severity=severity, review_state=state)
        fault = await (await conn.execute("SELECT id FROM app.hazard_flag WHERE report_id = %s", (row["id"],))).fetchone()
        if fault is not None:
            from ..linking import enqueue as find_links   # T7.22: its asset or circuit may have changed

            await find_links(conn, org, fault["id"])
        await _run(conn, org, sid, "extract", f"{engine} (rerun)", started, None)
        await emit(conn, org, "device", "report", user_id=session["user_id"], device_id=session["device_id"])
        await emit(conn, org, "dashboard", "report")


async def accept_checked(conn, session: dict, report_id) -> None:
    """Rscribe T7.8 (the plan's "Confirm is optional" after T7.6): the scouter checked the words and the
    checks flagged nothing, so the report is accepted now, as the phone's implicit confirm would after its
    undo window, and is not read back again. Recorded as the scouter's confirmation (`channel` =
    `transcript_check`); a confirmed hazard files its fault. It stays open to revision and to an explicit
    Confirm. Urgent and flagged reports are never eligible: they still need the scouter's Confirm."""
    from .. import faults
    from ..reports import save

    row = await (await conn.execute("SELECT * FROM app.report WHERE id = %s FOR UPDATE", (report_id,))).fetchone()
    if row is None or row["review_state"] != "machine_draft":
        return
    p = Principal(session["org_id"], session["user_id"], ("field_worker",), frozenset(), "")
    key = f"checked:{session['id']}"[:64]
    new, _ = await save(conn, p, row, kind="confirmation", raw={"action": "confirm", "channel": "transcript_check"},
                        digest=hashlib.sha256(key.encode()).digest(), key=key, before=render(row),
                        review_state="auto_accepted")
    await faults.flag_from_report(conn, p, new, "")


async def person_set(conn, report_id: str) -> set[str]:
    """The fields (and `title`) a person set on this report with `set_field` revisions."""
    rows = await (await conn.execute(
        """SELECT op->>'path' AS path FROM app.report_revision r, jsonb_array_elements(
               CASE WHEN jsonb_typeof(r.request->'ops') = 'array' THEN r.request->'ops' ELSE '[]' END) op
           WHERE r.report_id = %s AND op->>'op' = 'set_field'""", (report_id,))).fetchall()
    out = set()
    for r in rows:
        parts = (r["path"] or "").split("/")
        if r["path"] == "/title":
            out.add("title")
        elif len(parts) >= 3 and parts[1] == "fields":
            out.add(parts[2].replace("~1", "/").replace("~0", "~"))
    return out


async def file_safety_fault(conn, session: dict, ex: Extraction, report_id: str, at: list[float]) -> None:
    """Plan 2.2: a safety hazard goes on every map now, as `reported` (unconfirmed), linked to its report; at
    the report's location point (T7.29: where the cloud is likeliest, "two spans behind me" included)."""
    from ..faults import file_flag

    p = Principal(session["org_id"], session["user_id"], ("field_worker",), frozenset(), "")
    await file_flag(conn, p, hazard_type=ex.fields.get("hazard") or "unclassified_hazard",
                    severity=ex.severity, lon=at[0], lat=at[1],
                    note=f"From a voice report, not yet reviewed: {ex.fields.get('summary', '')}"[:1000],
                    report_id=report_id, key=f"pipeline:{session['id']}",
                    request_sha256=hashlib.sha256(f"pipeline:{session['id']}".encode()).digest(), request_id="")


def checked_transcript(tr: dict, v: dict | None) -> tuple[str, dict, str | None]:
    """What extraction reads (T7.5): the scouter's checked text when there is one, else what speech
    recognition heard; with the transcript to show and the report's `transcript_verification`."""
    if v is None:
        return tr["text"], tr["body"], None
    if v["mode"] in ("scouter", "urgent_after"):
        return v["verified_text"], v["verified_body"], "verified"
    return tr["text"], tr["body"], "unverified" if v["mode"] == "timeout" else "pending"


async def run_extractors(res, sid: str, text: str, vocab: Vocabulary) -> tuple[Extraction, str]:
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
    return merge(rules, model), engine


def build_bundle(session: dict, transcript: dict, ex: Extraction, flags: list[verify.Flag],
                 asset: verify.KnownAsset | None, location: dict, vocab: Vocabulary,
                 checked: str | None = None) -> dict[str, Any]:
    """The review bundle (schemas/review-bundle.schema.json) for one extracted report. `checked`: the
    report's `transcript_verification` (T7.5); a report from an unchecked transcript is never auto-accepted."""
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
    # The wider fields a scouter should see before confirming (T7.27): what the crew is told and sent.
    if fields.get("road_access") not in (None, "unknown"):
        slots.append(_slot("road_access", LABELS["road_access"], fields["road_access"], False,
                           ex.evidence.get("road_access"), transcript))
    if fields.get("crew_type_needed") not in (None, "unknown"):
        slots.append(_slot("crew_type_needed", LABELS["crew_type_needed"], fields["crew_type_needed"], False,
                           None, transcript))
    if fields.get("equipment_needed"):
        slots.append(_slot("equipment_needed", LABELS["equipment_needed"], ", ".join(fields["equipment_needed"]),
                           False, None, transcript))
    if fields.get("notes_for_others"):
        slots.append(_slot("notes_for_others", LABELS["notes_for_others"], fields["notes_for_others"], False, None,
                           transcript))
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
        "auto_accept_eligible": not flags and not urgent and checked != "unverified",
        "title": hazard.name if hazard else "Field report",
        "fields": fields, "slots": slots, "location": location,
        "confidence": {"overall": 0.5 if flags else 0.85},
        "review_policy": policy,
        "spoken_summary": spoken_summary(fields, hazard.name if hazard else None, flags),
    }
    if checked is not None:
        report["transcript_verification"] = checked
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
