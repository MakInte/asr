"""The accuracy loop's API (plan 2.4, pipeline/accuracy.py).

* `PUT /sessions/{sid}/transcript-correction`: what the worker actually said. The session's own worker,
  or a supervisor or admin for anyone's. The pair (machine, corrected) is what WER is measured on and what
  the boost list learns from.
* `GET /accuracy/reports`: the weekly WER per engine (supervisors, admins, auditors).
  `POST /accuracy/reports`: an admin runs the report and the boost refresh now, for the last `days`.
* `GET /setup/boost-terms`, `PUT`/`DELETE /setup/boost-terms/{term}`: the boost list; an admin adds
  `manual` terms; `correction` terms come and go with the weekly run.

The weekly run is `fv:accuracy_weekly` (Mondays 04:00 UTC, `maint` queue): one `fv:accuracy_report` per org.
"""

from __future__ import annotations

from datetime import UTC, datetime, timedelta
from typing import Annotated

from fastapi import APIRouter, Depends, Path, Query, Request, Response
from pydantic import BaseModel, ConfigDict, Field

from . import audit, jobqueue
from .access import allows, permit
from .db import Principal
from .pipeline import accuracy
from .problems import ApiError, not_found

router = APIRouter(tags=["accuracy"])

Sid = Annotated[str, Path(pattern=r"^[0-9A-HJKMNP-TV-Z]{26}$")]
Term = Annotated[str, Path(min_length=1, max_length=100)]


class CorrectionBody(BaseModel):
    model_config = ConfigDict(extra="forbid")
    text: str = Field(max_length=100_000)


class BoostBody(BaseModel):
    model_config = ConfigDict(extra="forbid")
    weight: int = Field(1, ge=1, le=1000)


class RunBody(BaseModel):
    model_config = ConfigDict(extra="forbid")
    days: int = Field(7, ge=1, le=366)


def correction_view(row, wer: tuple[int, int]) -> dict:
    errors, n = wer
    return {"session_id": row["session_id"], "engine": row["engine"], "machine": row["machine"],
            "corrected": row["corrected"], "errors": errors, "ref_words": n, "wer": errors / n if n else None,
            "corrected_by": str(row["corrected_by"]), "updated_at": row["updated_at"].isoformat()}


@router.put("/sessions/{sid}/transcript-correction", operation_id="putTranscriptCorrection")
async def put_correction(sid: Sid, body: CorrectionBody, request: Request,
                         p: Principal = Depends(permit("transcript.correct"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        session = await (await conn.execute("SELECT user_id FROM app.session WHERE id = %s", (sid,))).fetchone()
        if session is None:
            raise not_found("no such session")
        if session["user_id"] != p.user_id and not allows(p.roles, "transcript.correct_others"):
            raise ApiError(403, "forbidden", "only the session's worker, a supervisor or an admin corrects it")
        tr = await (await conn.execute("SELECT engine, text FROM app.session_transcript WHERE session_id = %s",
                                       (sid,))).fetchone()
        if tr is None:
            raise ApiError(409, "not_transcribed", "the session has no machine transcript to correct yet")
        row = await (await conn.execute(
            """INSERT INTO app.transcript_correction (org_id, session_id, engine, machine, corrected, corrected_by)
               VALUES (%s, %s, %s, %s, %s, %s)
               ON CONFLICT (org_id, session_id) DO UPDATE SET corrected = EXCLUDED.corrected,
                   corrected_by = EXCLUDED.corrected_by, updated_at = now()
               RETURNING *""", (p.org_id, sid, tr["engine"], tr["text"], body.text, p.user_id))).fetchone()
        out = correction_view(row, accuracy.wer(row["corrected"], row["machine"]))
        await audit.record(conn, p.org_id, str(p.user_id), "transcript.corrected", sid,
                           {"errors": out["errors"], "ref_words": out["ref_words"]}, request.state.request_id)
    return out


@router.get("/sessions/{sid}/transcript-correction", operation_id="getTranscriptCorrection")
async def get_correction(sid: Sid, request: Request, p: Principal = Depends(permit("transcript.correct"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(
            """SELECT c.*, s.user_id FROM app.transcript_correction c JOIN app.session s ON s.id = c.session_id
               WHERE c.session_id = %s""", (sid,))).fetchone()
    if row is None or (row["user_id"] != p.user_id and not allows(p.roles, "transcript.correct_others")):
        raise not_found("no correction for this session")
    return correction_view(row, accuracy.wer(row["corrected"], row["machine"]))


@router.get("/accuracy/reports", operation_id="listAccuracyReports")
async def list_reports(request: Request, engine: str | None = Query(None, max_length=200),
                       limit: int = Query(52, ge=1, le=520), p: Principal = Depends(permit("accuracy.read"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            "SELECT * FROM app.accuracy_report WHERE org_id = %s AND (%s::text IS NULL OR engine = %s) "
            "ORDER BY period_start DESC, engine LIMIT %s", (p.org_id, engine, engine, limit))).fetchall()
    return {"reports": [accuracy.view(r) for r in rows]}


@router.post("/accuracy/reports", operation_id="runAccuracyReport")
async def run_report(body: RunBody, request: Request, p: Principal = Depends(permit("accuracy.manage"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        end = (await (await conn.execute("SELECT now() AS t")).fetchone())["t"]   # the database's clock, as updated_at's
        reports = await accuracy.build_reports(conn, p.org_id, end - timedelta(days=body.days), end)
        terms = await accuracy.refresh_boost(conn, p.org_id, end)
        await audit.record(conn, p.org_id, str(p.user_id), "accuracy.report_run", str(p.org_id),
                           {"days": body.days, "engines": len(reports), "boost_terms": len(terms)},
                           request.state.request_id)
    return {"reports": reports, "boost_terms": terms}


@router.get("/setup/boost-terms", operation_id="listBoostTerms")
async def list_terms(request: Request, p: Principal = Depends(permit("setup.read"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            "SELECT term, weight, source, updated_at FROM app.boost_term WHERE org_id = %s ORDER BY weight DESC, term",
            (p.org_id,))).fetchall()
    return {"terms": [{**r, "updated_at": r["updated_at"].isoformat()} for r in rows]}


def _term(term: str) -> str:
    t = " ".join(term.lower().split())
    if not t or len(t) > 100:
        raise ApiError(422, "invalid_term", "a term is 1 to 100 characters")
    return t


@router.put("/setup/boost-terms/{term}", operation_id="putBoostTerm")
async def put_term(term: Term, body: BoostBody, request: Request, p: Principal = Depends(permit("setup.manage"))):
    t = _term(term)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(
            """INSERT INTO app.boost_term (org_id, term, weight, source) VALUES (%s, %s, %s, 'manual')
               ON CONFLICT (org_id, term) DO UPDATE SET weight = EXCLUDED.weight, source = 'manual', updated_at = now()
               RETURNING term, weight, source, updated_at""", (p.org_id, t, body.weight))).fetchone()
        await audit.record(conn, p.org_id, str(p.user_id), "setup.boost_term_set", t, {"weight": body.weight},
                           request.state.request_id)
    return {**row, "updated_at": row["updated_at"].isoformat()}


@router.delete("/setup/boost-terms/{term}", operation_id="deleteBoostTerm", status_code=204)
async def delete_term(term: Term, request: Request, p: Principal = Depends(permit("setup.manage"))):
    t = _term(term)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        cur = await conn.execute("DELETE FROM app.boost_term WHERE org_id = %s AND term = %s", (p.org_id, t))
        if cur.rowcount == 0:
            raise not_found("no such term")
        await audit.record(conn, p.org_id, str(p.user_id), "setup.boost_term_deleted", t, None, request.state.request_id)
    return Response(status_code=204)


# ---- the weekly run ----------------------------------------------------------------------------


@jobqueue.tasks.periodic(cron="0 4 * * 1", periodic_id="accuracy_weekly")
@jobqueue.tasks.task(name="accuracy_weekly", queue="maint")
async def accuracy_weekly(timestamp: int) -> None:
    """Fans out one report job per org (the worker has no cross-org read; `app.org_ids()` lists ids only)."""
    res = jobqueue.resources()
    async with res.db.tx() as conn:
        orgs = await (await conn.execute("SELECT id FROM app.org_ids()")).fetchall()
        for o in orgs:
            await jobqueue.enqueue(conn, "fv:accuracy_report", queue="maint",
                                   args={"org_id": str(o["id"]), "end": timestamp}, key=f"accuracy:{o['id']}:{timestamp}")


@jobqueue.tasks.task(name="accuracy_report", queue="maint")
async def accuracy_report(org_id: str, end: int) -> None:
    res = jobqueue.resources()
    until = datetime.fromtimestamp(end, UTC)
    async with res.db.tx(org_id) as conn:
        await accuracy.build_reports(conn, org_id, until - timedelta(days=7), until)
        await accuracy.refresh_boost(conn, org_id, until)
