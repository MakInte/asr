"""Report confirmations (R4) and revisions (R5), 09 §2.3, on the rows the stub result and the urgent
placeholder create (plan 13 T4.1).

Concurrency: every change needs `If-Match: "<version>"` (428 without it) and bumps `version`; a stale
one is 412 `version_conflict` with the current report in the problem body (09 §2.1, openapi.yaml).
`Idempotency-Key` is honoured per report: a replay with the same body returns the current state with
`Idempotent-Replayed: true`, even though its If-Match is stale by then.
"""

from __future__ import annotations

import copy
import hashlib
import json
import re
from typing import Annotated, Any, Literal

from fastapi import APIRouter, Depends, Header, Path, Request
from fastapi.responses import JSONResponse
from fieldvoice_core.review import GeoPoint, Report
from psycopg.types.json import Jsonb
from pydantic import BaseModel, ConfigDict, Field, ValidationError

from . import audit, faults
from .auth import READ
from .db import Database, Principal
from .deps import db, require
from .digest import jcs
from .problems import ApiError, not_found
from .push import session_device_token
from .access import allows
from .events import emit
from .push import sync as push_sync
from .report_store import SEVERITY_RANK, etag, render
from .sessions import ULID_RE, read_json, validation_errors

router = APIRouter(tags=["reports"])
Rid = Annotated[str, Path(min_length=1, max_length=64)]
IfMatch = Annotated[str | None, Header(alias="If-Match")]
IdemKey = Annotated[str | None, Header(alias="Idempotency-Key", max_length=64)]
SUPERVISORS = ("supervisor", "admin")
TYPE_RE = re.compile(r"^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+(@[0-9]+\.[0-9]+\.[0-9]+)?$")
RERUN_ORDER = {None: 0, "validate": 1, "extract": 2}


# ---- bodies (openapi.yaml ConfirmationRequest, RevisionRequest) -------------------------------


class _Body(BaseModel):
    model_config = ConfigDict(extra="ignore")


class ConfirmationBody(_Body):
    action: Literal["confirm", "cancel", "location_ok", "location_wrong"]
    channel: Literal["voice", "screen", "auto"]
    utterance_session_id: Annotated[str, Field(pattern=ULID_RE)] | None = None
    note: Annotated[str, Field(max_length=2000)] | None = None


class FixWords(_Body):
    op: Literal["fix_words"]
    transcript_id: str
    segment: Annotated[int, Field(ge=0)]
    from_word: Annotated[int, Field(ge=0)]
    to_word: Annotated[int, Field(ge=0)]
    text: str


class SetField(_Body):
    op: Literal["set_field"]
    path: str
    value: Any = None


class MovePin(_Body):
    op: Literal["move_pin"]
    point: GeoPoint


class ChangeType(_Body):
    op: Literal["change_type"]
    report_type: str


class SetSeverity(_Body):
    op: Literal["set_severity"]
    severity: Literal["info", "low", "medium", "high", "critical"]
    justification: str | None = None


Op = Annotated[FixWords | SetField | MovePin | ChangeType | SetSeverity, Field(discriminator="op")]


class RevisionBody(_Body):
    reason: str | None = None
    ops: Annotated[list[Op], Field(min_length=1, max_length=50)]


def parse(model: type[BaseModel], raw: Any) -> Any:
    try:
        return model.model_validate(raw)
    except ValidationError as e:
        raise ApiError(422, "schema_invalid_fields", "body does not match the API", errors=validation_errors(e)) from e


# ---- shared steps ----------------------------------------------------------------------------


async def load_report(conn, rid: str) -> dict[str, Any]:
    row = await (await conn.execute("SELECT * FROM app.report WHERE id = %s FOR UPDATE", (rid,))).fetchone()
    if row is None:  # also another org's or (for a field worker) another worker's report
        raise not_found("no such report")
    return row


def request_hash(kind: str, raw: Any) -> bytes:
    return hashlib.sha256(kind.encode() + b"\0" + jcs(raw)).digest()


async def replayed(conn, row, key: str | None, digest: bytes) -> dict[str, Any] | None:
    """The stored change for this Idempotency-Key, or None. Another body under the same key is 422."""
    if key is None:
        return None
    prev = await (await conn.execute(
        "SELECT * FROM app.report_revision WHERE report_id = %s AND idempotency_key = %s", (row["id"], key))).fetchone()
    if prev is not None and bytes(prev["request_sha256"]) != digest:
        raise ApiError(422, "idempotency_key_reused", "this Idempotency-Key was used with another body")
    return prev


def check_if_match(if_match: str | None, row) -> None:
    if if_match is None:
        raise ApiError(428, "precondition_required", 'If-Match: "<version>" is required')
    tags = [t.strip().removeprefix("W/") for t in if_match.split(",")]
    if etag(row["version"]) not in tags:
        raise ApiError(412, "version_conflict", f"the report is at version {row['version']}",
                       headers={"ETag": etag(row["version"])},
                       extra={"current_version": row["version"], "report": render(row)})


async def save(conn, p: Principal, row, *, kind: str, raw: Any, digest: bytes, key: str | None,
               before: dict[str, Any], rerun: str | None = None, **changes: Any) -> tuple[dict[str, Any], str]:
    """Apply column changes, bump the version, append the revision log row."""
    sets = ", ".join(f"{k} = %s" for k in changes)
    values = [Jsonb(v) if k == "body" else v for k, v in changes.items()]
    new = await (await conn.execute(
        f"UPDATE app.report SET {sets}{', ' if sets else ''}version = version + 1, updated_at = now() "
        "WHERE id = %s RETURNING *", (*values, row["id"]))).fetchone()
    rev = await (await conn.execute(
        """INSERT INTO app.report_revision (org_id, report_id, version, kind, actor, idempotency_key,
               request_sha256, request, before, after, rerun)
           VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s) RETURNING id""",
        (row["org_id"], row["id"], new["version"], kind, p.user_id, key, digest, Jsonb(raw), Jsonb(before),
         Jsonb(render(new)), rerun))).fetchone()
    await audit.record(conn, row["org_id"], str(p.user_id), f"report.{kind}", row["id"],
                       {"version": new["version"], "revision_id": str(rev["id"]), "request_sha256": digest.hex()})
    from . import embed

    if embed.report_text(before) != embed.report_text(new["body"]):   # T7.25: a new title or summary
        await embed.enqueue(conn, row["org_id"], "report", row["id"])
    from . import protocols

    if protocols.report_query(before) != protocols.report_query(new["body"]):   # T7.26: what it asks the guides
        await protocols.enqueue_refs(conn, row["org_id"], row["id"])
    return new, rev["id"]


def report_response(row, status: int = 200, replay: bool = False) -> JSONResponse:
    headers = {"ETag": etag(row["version"])}
    if replay:
        headers["Idempotent-Replayed"] = "true"
    return JSONResponse(render(row), status_code=status, headers=headers)


# ---- R4 confirmations ------------------------------------------------------------------------


@router.post("/reports/{rid}/confirmations", operation_id="confirmReport")
async def confirm_report(rid: Rid, request: Request, if_match: IfMatch = None, idem: IdemKey = None,
                         p: Principal = Depends(require(READ)), database: Database = Depends(db)):
    raw = await read_json(request, 16 * 1024)
    body: ConfirmationBody = parse(ConfirmationBody, raw)
    digest = request_hash("confirmation", raw)
    async with database.as_principal(p, request.state.request_id) as conn:
        row = await load_report(conn, rid)
        if row["user_id"] != p.user_id:
            raise ApiError(403, "forbidden", "only the report's author confirms it (09 R4)")
        if await replayed(conn, row, idem, digest):
            return report_response(row, replay=True)
        check_if_match(if_match, row)
        changes = confirmation_changes(row, body)
        if changes is None:  # already in that state: nothing to change, no new version
            return report_response(row)
        new, _ = await save(conn, p, row, kind="confirmation", raw=raw, digest=digest, key=idem,
                            before=render(row), **changes)
        if new["review_state"] in ("confirmed", "auto_accepted"):
            # 14 T6.6: a confirmed hazard Report with a pin becomes a fault every crew sees.
            await faults.flag_from_report(conn, p, new, request.state.request_id)
    return report_response(new)


def confirmation_changes(row, body: ConfirmationBody) -> dict[str, Any] | None:
    """09 §2.3 R4 as column changes, or None for a no-op. Illegal moves are 409 `invalid_transition`."""
    state, action = row["review_state"], body.action
    policy = row["body"].get("review_policy", {}).get("kind")
    if state == "withdrawn":
        raise ApiError(409, "invalid_transition", "the report was withdrawn")
    if action == "cancel":
        # An urgent report stays visible to supervisors with the "worker withdrew" marker; urgency and
        # severity are untouched, because only a supervisor can close it.
        return {"review_state": "withdrawn", "worker_withdrew": True}
    if policy == "answer":
        raise ApiError(409, "invalid_transition", "an answer is never confirmed")
    if action == "confirm" and body.channel == "auto":
        if not row["body"].get("auto_accept_eligible") or policy != "implicit":
            raise ApiError(409, "invalid_transition", "this report is not eligible for auto-accept")
        if state not in ("machine_draft", "pending_review"):
            raise ApiError(409, "invalid_transition", f"the report is already {state}")
        return {"review_state": "auto_accepted"}
    if action == "confirm":
        if state == "confirmed":
            return None
        return {"review_state": "confirmed", "review_reason": None}
    if action == "location_ok":
        return {"location_review": "ok",
                "review_reason": None if row["review_reason"] == "location_disputed" else row["review_reason"]}
    # location_wrong: back to review; the phone then offers the pin editor (R5 move_pin).
    return {"review_state": "pending_review", "review_reason": "location_disputed", "location_review": "disputed"}


# ---- R5 revisions ----------------------------------------------------------------------------


@router.post("/reports/{rid}/revisions", operation_id="reviseReport")
async def revise_report(rid: Rid, request: Request, if_match: IfMatch = None, idem: IdemKey = None,
                        p: Principal = Depends(require(READ)), database: Database = Depends(db)):
    raw = await read_json(request, 256 * 1024)
    body: RevisionBody = parse(RevisionBody, raw)
    digest = request_hash("revision", raw)
    supervisor = allows(p.roles, "report.revise_others")
    async with database.as_principal(p, request.state.request_id) as conn:
        row = await load_report(conn, rid)
        if row["user_id"] != p.user_id and not supervisor:
            raise ApiError(403, "forbidden", "only the author or a supervisor revises a report (09 R5)")
        prev = await replayed(conn, row, idem, digest)
        if prev is not None:
            return accepted(prev["id"], prev["version"], prev["rerun"], replay=True)
        check_if_match(if_match, row)
        if row["review_state"] == "withdrawn" and not supervisor:
            raise ApiError(409, "invalid_transition", "the report was withdrawn")

        result = await (await conn.execute(
            "SELECT transcript, source FROM app.session_result WHERE session_id = %s FOR UPDATE",
            (row["session_id"],))).fetchone()
        transcript = copy.deepcopy(result["transcript"]) if result else None
        report = render(row)
        before = copy.deepcopy(report)
        rerun, changes = None, {}
        for i, op in enumerate(body.ops):
            rerun = max(rerun, apply_op(report, op, i, row, supervisor, transcript, changes), key=RERUN_ORDER.get)
        try:
            Report.model_validate(report)
        except (ValidationError, ValueError) as e:
            errors = validation_errors(e) if isinstance(e, ValidationError) else [{"pointer": "", "message": str(e)}]
            raise ApiError(422, "schema_invalid_fields", "the revised report is not valid", errors=errors) from e
        if transcript is not None and result and transcript != result["transcript"]:
            await conn.execute("UPDATE app.session_result SET transcript = %s WHERE session_id = %s",
                               (Jsonb(transcript), row["session_id"]))
        body_cols = {k: v for k, v in report.items()
                     if k not in ("id", "version", "type", "severity", "urgent", "review_state")}
        new, rev_id = await save(conn, p, row, kind="revision", raw=raw, digest=digest, key=idem, before=before,
                                 rerun=rerun, body=body_cols, report_type=report["type"],
                                 severity=report["severity"], **changes)
        if rerun == "extract" and any(isinstance(op, FixWords) for op in body.ops) and request.app.state.pipeline \
                and result is not None and result["source"].startswith("pipeline:"):
            # The words changed: make the report again from them (T7.5; before, `rerun` was only recorded).
            from .pipeline.jobs import enqueue_reextract

            await enqueue_reextract(conn, p.org_id, row["session_id"], p.user_id, rev_id)
        # Someone else changed the author's report: their phone refetches it (T4.2). Normal priority, since
        # nothing new needs their review now.
        token = None
        if row["user_id"] != p.user_id:
            await emit(conn, p.org_id, "device", "report", user_id=row["user_id"])
            token = await session_device_token(conn, row["session_id"])
    await push_sync(request.app.state.push, token, high=False)
    return accepted(rev_id, new["version"], rerun)


def accepted(rev_id: str, version: int, rerun: str | None, replay: bool = False) -> JSONResponse:
    headers = {"ETag": etag(version)}
    if replay:
        headers["Idempotent-Replayed"] = "true"
    return JSONResponse({"revision_id": rev_id, "version": version, "rerun": rerun}, status_code=202, headers=headers)


def op_error(i: int, message: str, field: str = "") -> ApiError:
    return ApiError(422, "schema_invalid_fields", message, errors=[{"pointer": f"/ops/{i}{field}", "message": message}])


def apply_op(report: dict[str, Any], op, i: int, row, supervisor: bool, transcript: dict | None,
             changes: dict[str, Any]) -> str | None:
    """Apply one op to `report` (and `transcript`) in place; returns the pipeline stage to re-run (09 §4.6)."""
    if isinstance(op, SetSeverity):
        # The AI and the worker may raise severity; only a supervisor lowers it (09 §2.3 R5).
        if SEVERITY_RANK[op.severity] < SEVERITY_RANK[report["severity"]] and not supervisor:
            raise ApiError(403, "forbidden", "lowering severity needs a supervisor")
        report["severity"] = op.severity
        return None
    if isinstance(op, SetField):
        set_pointer(report, op.path, op.value, i)
        return "validate"
    if isinstance(op, MovePin):
        report["location"] = {"verdict": "pin", "point": op.point.model_dump(mode="json", exclude_none=True),
                              "radius68_m": 0, "explanation": "Set by you on the map."}
        changes["location_review"] = "user_set"
        if row["review_reason"] == "location_disputed":
            changes["review_reason"] = None
        return None
    if isinstance(op, ChangeType):
        if not TYPE_RE.match(op.report_type):
            raise op_error(i, "report_type must look like pack.type or pack.type@1.0.0", "/report_type")
        report["type"] = op.report_type if "@" in op.report_type else op.report_type + "@1.0.0"
        return "extract"
    # FixWords: tokens are the segment text split on whitespace; [from_word, to_word) is replaced.
    if transcript is None or transcript.get("id") != op.transcript_id:
        raise op_error(i, "no such transcript for this report", "/transcript_id")
    seg = next((s for s in transcript["segments"] if s["idx"] == op.segment), None)
    if seg is None:
        raise op_error(i, "no such segment", "/segment")
    words = seg["text"].split()
    if not op.from_word < op.to_word <= len(words):
        raise op_error(i, f"need from_word < to_word <= {len(words)}", "/to_word")
    seg["text"] = " ".join(words[:op.from_word] + op.text.split() + words[op.to_word:])
    seg.pop("words", None)  # word timings no longer line up with the text
    transcript["kind"] = "human"
    return "extract"


def set_pointer(report: dict[str, Any], path: str, value: Any, i: int) -> None:
    """JSON pointer (RFC 6901) under /fields, or /title."""
    if path == "/title":
        if not isinstance(value, str):
            raise op_error(i, "title must be a string", "/value")
        report["title"] = value
        return
    parts = [p.replace("~1", "/").replace("~0", "~") for p in path.split("/")[1:]] if path.startswith("/") else []
    if len(parts) < 2 or parts[0] != "fields" or any(p == "" for p in parts[1:]):
        raise op_error(i, "path must be /title or a JSON pointer under /fields", "/path")
    node = report["fields"]
    for key in parts[1:-1]:
        node = node.setdefault(key, {})
        if not isinstance(node, dict):
            raise op_error(i, f"{key} is not an object", "/path")
    node[parts[-1]] = value
    if len(parts) == 2:  # a top-level field read back as a slot: show what the worker set
        for slot in report["slots"]:
            if slot["key"] == parts[1]:
                slot["display"] = value if isinstance(value, str) else json.dumps(value)
                slot["confidence"] = 1.0
