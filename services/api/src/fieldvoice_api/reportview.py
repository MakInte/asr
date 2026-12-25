"""The dashboard's report list and report detail, and audio playback (plan 4.2).

`GET /reports`: reports by time, author, review state, urgency and storm event (its time window), newest
first, with a keyset cursor. Field workers see only their own (RLS `fw_own_reports`); everyone sees only
their territories.

`GET /reports/{rid}`: the report with what a reviewer needs beside it: the verifier's flags (from
`fields.verification`), the transcript, the session's photos, the device trail from 10 minutes before the
session opened until it was complete, the audio chunks, and every confirmation and revision.

`GET /sessions/{sid}/audio/{seq}`: one FLAC chunk as uploaded (a hardened session's through the unwrap
service). Supervisors, admins and auditors only; every playback is in the audit log. 410 once the
audio was deleted (discard or retention).
"""

from __future__ import annotations

import base64
import json
from datetime import datetime
from types import SimpleNamespace
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, Path, Query, Request, Response
from fastapi.responses import JSONResponse

from . import audit, captions, photos, protocols
from .access import permit
from .db import Principal
from .geoformats import MEDIA, Field, Track, TrackPoint, segment_breaks, write_gpx
from .problems import ApiError, not_found
from .report_store import etag, render
from .sessions import ULID_RE

router = APIRouter(tags=["reports"])

Rid = Annotated[str, Path(min_length=1, max_length=64)]
ReviewState = Literal["machine_draft", "pending_review", "confirmed", "auto_accepted", "withdrawn"]
TRAIL_LEAD_MIN = 10
TRAIL_MAX_POINTS = 2000


def _cursor(created_at: datetime, rid: str) -> str:
    return base64.urlsafe_b64encode(json.dumps([created_at.isoformat(), rid]).encode()).decode().rstrip("=")


def _uncursor(c: str) -> tuple[str, str]:
    try:
        at, rid = json.loads(base64.urlsafe_b64decode(c + "=" * (-len(c) % 4)))
        datetime.fromisoformat(at)
        return at, str(rid)
    except Exception:  # noqa: BLE001 - anything unreadable is the caller's mistake
        raise ApiError(422, "invalid_cursor", "the cursor is not one this server gave") from None


async def session_trail(conn, s) -> list[dict]:
    """The device's trail from `TRAIL_LEAD_MIN` before the session opened until it was complete (or now)."""
    if s is None:
        return []
    return await (await conn.execute(
        f"""SELECT t_utc, ST_X(geom::geometry) AS lon, ST_Y(geom::geometry) AS lat, accuracy_m, speed_mps, alt_m,
                   boot
            FROM app.device_trail WHERE device_id = %s AND t_utc IS NOT NULL
              AND t_utc >= %s - interval '{TRAIL_LEAD_MIN} minutes'
              AND t_utc <= coalesce(%s, %s, now())
            ORDER BY t_utc LIMIT {TRAIL_MAX_POINTS}""",
        (s["device_id"], s["t0_utc"], s["completed_at"], s["finalized_at"]))).fetchall()


def summary(r) -> dict:
    """A list row: enough to draw the table and the map pin without the body's slots."""
    body = r["body"] or {}
    loc = body.get("location") or {}
    flags = ((body.get("fields") or {}).get("verification") or {}).get("flags") or []
    return {"id": r["id"], "version": r["version"], "session_id": r["session_id"], "user_id": str(r["user_id"]),
            "type": r["report_type"], "severity": r["severity"], "urgent": r["urgent"],
            "review_state": r["review_state"], "review_reason": r["review_reason"],
            "location": loc or None, "flag_count": len(flags), "spoken_summary": body.get("spoken_summary"),
            "created_at": r["created_at"].isoformat(), "updated_at": r["updated_at"].isoformat()}


@router.get("/reports", operation_id="listReports")
async def list_reports(request: Request, p: Principal = Depends(permit("report.read")),
                       storm_event_id: Annotated[str | None, Query(pattern=r"^stm_[0-9a-f]{32}$")] = None,
                       user_id: Annotated[str | None, Query(pattern=r"^[0-9a-f-]{36}$")] = None,
                       review_state: Annotated[list[ReviewState] | None, Query()] = None,
                       urgent: bool | None = None,
                       since: datetime | None = None, until: datetime | None = None,
                       cursor: Annotated[str | None, Query(max_length=200)] = None,
                       limit: Annotated[int, Query(ge=1, le=500)] = 100):
    after = _uncursor(cursor) if cursor else None
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        window = None
        if storm_event_id:
            window = await (await conn.execute("SELECT started_at, ended_at FROM app.storm_event WHERE id = %s",
                                               (storm_event_id,))).fetchone()
            if window is None:
                raise ApiError(422, "unknown_storm_event", "no such storm event")
        rows = await (await conn.execute(
            """SELECT r.* FROM app.report r
               WHERE (%(uid)s::uuid IS NULL OR r.user_id = %(uid)s::uuid)
                 AND (%(rs)s::text[] IS NULL OR r.review_state = ANY(%(rs)s))
                 AND (%(urgent)s::boolean IS NULL OR r.urgent = %(urgent)s)
                 AND (%(since)s::timestamptz IS NULL OR r.created_at >= %(since)s)
                 AND (%(until)s::timestamptz IS NULL OR r.created_at < %(until)s)
                 AND (%(ws)s::timestamptz IS NULL OR r.created_at >= %(ws)s)
                 AND (%(we)s::timestamptz IS NULL OR r.created_at < %(we)s)
                 AND (%(ca)s::timestamptz IS NULL OR (r.created_at, r.id) < (%(ca)s::timestamptz, %(cid)s))
               ORDER BY r.created_at DESC, r.id DESC LIMIT %(limit)s""",
            {"uid": user_id, "rs": review_state, "urgent": urgent, "since": since, "until": until,
             "ws": window["started_at"] if window else None, "we": window["ended_at"] if window else None,
             "ca": after[0] if after else None, "cid": after[1] if after else None, "limit": limit + 1})).fetchall()
    more = len(rows) > limit
    rows = rows[:limit]
    return {"reports": [summary(r) for r in rows],
            "next_cursor": _cursor(rows[-1]["created_at"], rows[-1]["id"]) if more else None}


@router.get("/reports/{rid}", operation_id="getReport")
async def get_report(rid: Rid, request: Request, p: Principal = Depends(permit("report.read"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        r = await (await conn.execute("SELECT * FROM app.report WHERE id = %s", (rid,))).fetchone()
        if r is None:
            raise not_found("no such report")
        s = await (await conn.execute(
            """SELECT id, user_id, device_id, purpose, tz, t0_utc, state, stage, outcome, created_at,
                      finalized_at, completed_at FROM app.session WHERE id = %s""", (r["session_id"],))).fetchone()
        tr = await (await conn.execute(
            "SELECT engine, body, text, audio_ms, created_at FROM app.session_transcript WHERE session_id = %s",
            (r["session_id"],))).fetchone()
        res = await (await conn.execute("SELECT source, transcript FROM app.session_result WHERE session_id = %s",
                                        (r["session_id"],))).fetchone()
        revs = await (await conn.execute(
            """SELECT version, kind, actor, request, before, after, rerun, created_at FROM app.report_revision
               WHERE report_id = %s ORDER BY version""", (rid,))).fetchall()
        pics = await (await conn.execute(
            f"SELECT {photos.COLS} FROM app.photo WHERE session_id = %s ORDER BY taken_at, id",
            (r["session_id"],))).fetchall()
        pics = await captions.attach(conn, pics)   # T7.28
        checked = await (await conn.execute(
            "SELECT photo_ids FROM app.session_verification WHERE session_id = %s AND submitted_at IS NOT NULL",
            (r["session_id"],))).fetchone()
        procedures = await protocols.refs_of(conn, rid)   # T7.26: null until looked up
        chunks = await (await conn.execute(
            "SELECT seq, bytes, codec, offset_ms, dur_ms, encrypted FROM app.audio_chunk WHERE session_id = %s "
            "ORDER BY seq", (r["session_id"],))).fetchall()
        trail = await session_trail(conn, s)
    report = render(r)
    fields = report.get("fields") or {}
    transcript = None
    if tr is not None:
        transcript = {"source": "pipeline", "engine": tr["engine"], "text": tr["text"], "audio_ms": tr["audio_ms"],
                      "body": tr["body"]}
    elif res is not None and res["transcript"] is not None:
        transcript = {"source": res["source"], "engine": None, "text": res["transcript"].get("text"),
                      "audio_ms": None, "body": res["transcript"]}
    body = {
        "report": report,
        "verification": fields.get("verification") or {"ok": True, "flags": []},
        "session": None if s is None else {
            "id": s["id"], "user_id": str(s["user_id"]), "device_id": str(s["device_id"]), "purpose": s["purpose"],
            "tz": s["tz"], "t0_utc": s["t0_utc"].isoformat(), "state": str(s["state"]),
            "stage": s["stage"], "outcome": s["outcome"],
            "completed_at": s["completed_at"].isoformat() if s["completed_at"] else None},
        "transcript": transcript,
        # T7.7: each photo's own signed fix; `kept` is the scouter's choice at the transcript check (T7.6),
        # null when they didn't check it. A photo left out stays in the record, as evidence is never dropped.
        "photos": [{**photos.view(x), "kept": None if checked is None else x["id"] in checked["photo_ids"]}
                   for x in pics],
        "audio": [{"seq": c["seq"], "bytes": c["bytes"], "codec": c["codec"], "offset_ms": c["offset_ms"],
                   "dur_ms": c["dur_ms"], "encrypted": c["encrypted"]} for c in chunks],
        "trail": [{"t": t["t_utc"].isoformat(), "point": {"type": "Point", "coordinates": [t["lon"], t["lat"]]},
                   "accuracy_m": t["accuracy_m"], "speed_mps": t["speed_mps"]} for t in trail],
        "trail_truncated": len(trail) == TRAIL_MAX_POINTS,
        "protocols": procedures,
        "revisions": [{"version": v["version"], "kind": v["kind"], "actor": str(v["actor"]),
                       "request": v["request"], "before": v["before"], "after": v["after"], "rerun": v["rerun"],
                       "at": v["created_at"].isoformat()} for v in revs],
    }
    return JSONResponse(body, headers={"ETag": etag(r["version"])})


@router.get("/reports/{rid}/gpx", operation_id="getReportGpx")
async def get_report_gpx(rid: Rid, request: Request, p: Principal = Depends(permit("report.read"))):
    """T7.34: one report for a GPS: its pin as a waypoint (values in `desc`), each photo with a fix as a
    waypoint, and the scouter's track around the session (the same window and points as `getReport`'s
    `trail`) as a track. Who may read the report may have its GPX; every download is audited."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        r = await (await conn.execute(
            "SELECT *, ST_X(geom::geometry) AS lon, ST_Y(geom::geometry) AS lat FROM app.report WHERE id = %s",
            (rid,))).fetchone()
        if r is None:
            raise not_found("no such report")
        s = await (await conn.execute(
            "SELECT id, device_id, t0_utc, finalized_at, completed_at FROM app.session WHERE id = %s",
            (r["session_id"],))).fetchone()
        pics = await (await conn.execute(
            f"SELECT {photos.COLS} FROM app.photo WHERE session_id = %s ORDER BY taken_at, id",
            (r["session_id"],))).fetchall()
        trail = await session_trail(conn, s)
        await audit.record(conn, p.org_id, str(p.user_id), "report.gpx", rid,
                           {"photos": len(pics), "trail_points": len(trail)}, request.state.request_id)
    body = r["body"] or {}
    point = None if r["lon"] is None else {"type": "Point", "coordinates": [r["lon"], r["lat"]]}
    # one field list for the report and its photos: a value a waypoint doesn't have is simply not written
    fields = [Field("title", "string"), Field("type", "string"), Field("severity", "string"),
              Field("urgent", "boolean"), Field("review_state", "string"), Field("location", "string"),
              Field("spoken_summary", "string"), Field("photo_of", "string"), Field("acc_m", "number")]
    feats = [{"id": rid, "geometry": point, "time": r["created_at"], "title": body.get("title"),
              "type": r["report_type"], "severity": r["severity"], "urgent": r["urgent"],
              "review_state": r["review_state"], "location": (body.get("location") or {}).get("verdict"),
              "spoken_summary": body.get("spoken_summary")}]
    feats += [{"id": x["id"], "geometry": {"type": "Point", "coordinates": [x["lon"], x["lat"]]},
               "time": x["taken_at"], "photo_of": rid, "acc_m": x["acc_m"]}
              for x in pics if x["lon"] is not None and x["content_deleted_at"] is None]
    breaks = segment_breaks([(t["t_utc"], t["boot"]) for t in trail])
    track = Track(f"{rid} track", [TrackPoint(t["lon"], t["lat"], t["t_utc"], t["alt_m"]) for t in trail],
                  f"the device trail from {TRAIL_LEAD_MIN} minutes before the session until it was complete"
                  + ("; truncated" if len(trail) == TRAIL_MAX_POINTS else ""), breaks)
    out, _ = write_gpx(f"Rscribe report {rid}", fields, feats, "Rscribe report export", [track] if trail else [],
                       time_field="time")
    return Response(out, media_type=MEDIA["gpx"], headers={
        "Content-Disposition": f'attachment; filename="rscribe-{rid}.gpx"', "Cache-Control": "private, no-store"})


def _missing(e: Exception) -> bool:
    """The object store has no such key (memory, file or S3 store)."""
    if isinstance(e, (KeyError, FileNotFoundError)):
        return True
    code = getattr(e, "response", {}).get("Error", {}).get("Code") if hasattr(e, "response") else None
    return code in ("NoSuchKey", "404")


@router.get("/sessions/{sid}/audio/{seq}", operation_id="getSessionAudio")
async def get_audio(sid: Annotated[str, Path(pattern=ULID_RE)], seq: Annotated[int, Path(ge=1, le=9999)],
                    request: Request, p: Principal = Depends(permit("audio.play"))):
    from .pipeline.jobs import StageFailed, chunk_audio

    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        s = await (await conn.execute("SELECT id, manifest FROM app.session WHERE id = %s", (sid,))).fetchone()
        if s is None:
            raise not_found("no such session")
        c = await (await conn.execute(
            "SELECT seq, object_key, codec, encrypted, deleted_at FROM app.audio_chunk "
            "WHERE session_id = %s AND seq = %s", (sid, seq))).fetchone()
        if c is None:
            raise ApiError(410, "audio_gone", "this chunk was never stored or has been deleted")
        if c["deleted_at"] is not None:
            raise ApiError(410, "audio_gone",
                           f"this chunk was deleted under the retention rule on {c['deleted_at']:%Y-%m-%d}")
        await audit.record(conn, p.org_id, str(p.user_id), "audio.played", f"{sid}/{seq}", None,
                           request.state.request_id)
    res = SimpleNamespace(store=request.app.state.store, unwrapper=request.app.state.unwrapper)
    try:
        [data] = await chunk_audio(res, dict(s), [dict(c)])
    except StageFailed as e:
        raise ApiError(503, "audio_unavailable", str(e)) from None
    except Exception as e:  # noqa: BLE001
        if not _missing(e):
            raise
        raise ApiError(410, "audio_gone", "the audio object has been deleted") from None
    return Response(data, media_type="audio/flac" if c["codec"] == "flac" else "application/octet-stream",
                    headers={"Cache-Control": "no-store"})
