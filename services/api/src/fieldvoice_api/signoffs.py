"""Closeout sign-offs (plan 3.5).

A sign-off answers one version of an org checklist template (setup.py) for a fault, a work order or
both, and records who signed (`signer`, and the name they typed), when (the server's clock) and where
(`point`, required). It is never changed: a correction is a new sign-off that `supersedes` the old one,
and the newest in a chain is the one in force.

Answers are checked against the template: every required item answered, each answer of its item's kind
(`check` ticked, `yes_no` a boolean, `number` within `min`/`max`, `choice` one of `choices`, `text`
non-empty, `photo` the id of a photo of the same fault). Anything else is 422 `checklist_incomplete`
with an error per item.

The "Safe to Re-Energize" checklist is the template with code `safe_to_reenergize` (REENERGIZE). While
the org's `reenergize_checklist_required` is on, a fault becomes `verified` only after such a sign-off
for it or for a work order it is on (faults.py).
"""

from __future__ import annotations

import hashlib
from typing import Annotated, Any

from fastapi import APIRouter, Depends, Path, Query, Request
from fastapi.responses import JSONResponse
from pydantic import Field

from . import audit
from .access import allows, permit
from .db import Principal
from .digest import jcs
from .events import emit_both
from .faults import GeoPoint, _Closed, lonlat, parse
from .problems import ApiError, not_found
from .sessions import read_json
from .setup import TemplateBody

router = APIRouter(tags=["closeout"])

REENERGIZE = "safe_to_reenergize"
SGN = r"^sgn_[0-9a-f]{32}$"
FLT = r"^flt_[0-9a-f]{32}$"
WO = r"^wo_[0-9a-f]{32}$"
CODE = r"^[a-z][a-z0-9_]{0,47}$"
SignOffId = Annotated[str, Path(pattern=SGN)]


class SignOffBody(_Closed):
    template_code: Annotated[str, Field(pattern=CODE)]
    template_version: Annotated[int, Field(ge=1)] | None = None
    flag_id: Annotated[str, Field(pattern=FLT)] | None = None
    work_order_id: Annotated[str, Field(pattern=WO)] | None = None
    answers: dict[Annotated[str, Field(pattern=CODE)], Any]
    signer_name: Annotated[str, Field(min_length=1, max_length=200)]
    point: GeoPoint
    supersedes: Annotated[str, Field(pattern=SGN)] | None = None


COLS = """id, kind, flag_id, work_order_id, template_code, template_version, answers, signer, signer_name,
          ST_X(geom::geometry) AS lon, ST_Y(geom::geometry) AS lat, supersedes, signed_at"""


def view(r, superseded_by: str | None = None) -> dict:
    return {"id": r["id"], "kind": r["kind"], "flag_id": r["flag_id"], "work_order_id": r["work_order_id"],
            "template_code": r["template_code"], "template_version": r["template_version"], "answers": r["answers"],
            "signer": str(r["signer"]), "signer_name": r["signer_name"],
            "point": {"type": "Point", "coordinates": [r["lon"], r["lat"]]}, "supersedes": r["supersedes"],
            "superseded_by": superseded_by, "signed_at": r["signed_at"].isoformat()}


def check_answers(template: TemplateBody, answers: dict[str, Any], photos: set[str]) -> list[dict[str, str]]:
    """What's missing or wrong, as problem `errors`; empty when the checklist is complete."""
    errors: list[dict[str, str]] = []
    items = {i.id: i for i in template.items}
    for key in sorted(set(answers) - set(items)):
        errors.append({"pointer": f"/answers/{key}", "message": "not an item of this checklist"})
    for item in template.items:
        ptr, v = f"/answers/{item.id}", answers.get(item.id)
        if v is None:
            if item.required:
                errors.append({"pointer": ptr, "message": f"required: {item.text}"})
            continue
        ok = {"check": lambda: v is True,
              "yes_no": lambda: isinstance(v, bool),
              "text": lambda: isinstance(v, str) and 0 < len(v.strip()) and len(v) <= 2000,
              "number": lambda: (isinstance(v, int | float) and not isinstance(v, bool)
                                 and (item.min is None or v >= item.min) and (item.max is None or v <= item.max)),
              "choice": lambda: v in (item.choices or []),
              "photo": lambda: isinstance(v, str) and v in photos}[item.kind]()
        if not ok:
            why = {"check": "must be ticked", "yes_no": "answer yes or no", "text": "write something",
                   "number": f"a number{'' if item.min is None else f' from {item.min:g}'}"
                             f"{'' if item.max is None else f' to {item.max:g}'}",
                   "choice": f"one of {', '.join(item.choices or [])}",
                   "photo": "the id of a photo of this fault"}[item.kind]
            errors.append({"pointer": ptr, "message": f"{why}: {item.text}"})
    return errors


@router.post("/sign-offs", operation_id="createSignOff")
async def create_sign_off(request: Request, p: Principal = Depends(permit("sign_off.create"))):
    raw = await read_json(request, 64 * 1024)
    body: SignOffBody = parse(SignOffBody, raw)
    if body.flag_id is None and body.work_order_id is None:
        raise ApiError(422, "unlinked_sign_off", "a sign-off is for a fault, a work order or both")
    sha = hashlib.sha256(jcs(raw)).digest()
    lon, lat = lonlat(body.point)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        tpl = await (await conn.execute(
            "SELECT code, version, kind, body FROM app.template WHERE code = %s AND (%s::int IS NULL OR version = %s) "
            "ORDER BY version DESC LIMIT 1", (body.template_code, body.template_version, body.template_version))
        ).fetchone()
        if tpl is None or tpl["kind"] != "checklist":
            raise ApiError(422, "unknown_template", "no such checklist template")
        flags: list[str] = []
        if body.flag_id:
            if await (await conn.execute("SELECT 1 FROM app.hazard_flag WHERE id = %s",
                                         (body.flag_id,))).fetchone() is None:
                raise ApiError(422, "unknown_flag", "no such fault")
            flags.append(body.flag_id)
        if body.work_order_id:
            wo = await (await conn.execute("SELECT crew_id FROM app.work_order WHERE id = %s",
                                           (body.work_order_id,))).fetchone()
            mine = await (await conn.execute(
                "SELECT crew_id FROM app.crew_member WHERE user_id = %s AND left_at IS NULL", (p.user_id,))).fetchone()
            if wo is None or (not allows(p.roles, "work_order.read_all")
                              and (mine is None or mine["crew_id"] != wo["crew_id"])):
                raise ApiError(422, "unknown_work_order", "no such work order of your crew")
            on = await (await conn.execute("SELECT flag_id FROM app.work_order_flag WHERE work_order_id = %s",
                                           (body.work_order_id,))).fetchall()
            if body.flag_id and body.flag_id not in [r["flag_id"] for r in on]:
                raise ApiError(422, "unknown_flag", "the fault is not on that work order")
            flags += [r["flag_id"] for r in on if r["flag_id"] not in flags]
        photos = {r["id"] for r in await (await conn.execute(
            "SELECT id FROM app.photo WHERE flag_id = ANY(%s) AND layer = 'photo'", (flags,))).fetchall()}
        errors = check_answers(TemplateBody.model_validate(tpl["body"]), body.answers, photos)
        if errors:
            raise ApiError(422, "checklist_incomplete", "the checklist isn't complete", errors=errors)
        if body.supersedes:
            old = await (await conn.execute(
                "SELECT kind, flag_id, work_order_id FROM app.sign_off WHERE id = %s",
                (body.supersedes,))).fetchone()
            if old is None:
                raise ApiError(422, "unknown_sign_off", "no such sign-off to correct")
            if (old["kind"], old["flag_id"], old["work_order_id"]) != (tpl["code"], body.flag_id, body.work_order_id):
                raise ApiError(422, "unknown_sign_off", "a correction is for the same checklist, fault and work order")
            if await (await conn.execute("SELECT 1 FROM app.sign_off WHERE supersedes = %s",
                                         (body.supersedes,))).fetchone():
                raise ApiError(409, "already_superseded", "that sign-off was already corrected; correct the newest")
        try:
            row = await _insert(conn, p, tpl, body, lon, lat, sha)
        except Exception as e:  # noqa: BLE001 - two corrections of one sign-off at once: the unique index decides
            if getattr(e, "sqlstate", None) == "23505":
                raise ApiError(409, "already_superseded", "that sign-off was just corrected; correct the newest") from None
            raise
        await audit.record(conn, p.org_id, str(p.user_id), "sign_off.signed", row["id"],
                           {"template": f"{tpl['code']}/{tpl['version']}", "flag_id": body.flag_id,
                            "work_order_id": body.work_order_id, "supersedes": body.supersedes},
                           request.state.request_id)
        if flags:
            await emit_both(conn, p.org_id, "hazard_flag")
    return JSONResponse(view(row), status_code=201)


async def _insert(conn, p: Principal, tpl, body: SignOffBody, lon: float, lat: float, sha: bytes):
    async with conn.transaction():   # a savepoint, so a unique violation leaves the transaction usable
        return await (await conn.execute(
            f"""INSERT INTO app.sign_off (org_id, kind, flag_id, work_order_id, template_code, template_version,
                                          answers, signer, signer_name, geom, request_sha256, supersedes)
                VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, ST_SetSRID(ST_MakePoint(%s, %s), 4326)::geography, %s, %s)
                RETURNING {COLS}""",
            (p.org_id, tpl["code"], body.flag_id, body.work_order_id, tpl["code"], tpl["version"],
             _jsonb(body.answers), p.user_id, body.signer_name, lon, lat, sha, body.supersedes))).fetchone()


def _jsonb(v):
    from psycopg.types.json import Jsonb

    return Jsonb(v)


async def _superseded(conn, ids: list[str]) -> dict[str, str]:
    rows = await (await conn.execute("SELECT id, supersedes FROM app.sign_off WHERE supersedes = ANY(%s)",
                                     (ids,))).fetchall()
    return {r["supersedes"]: r["id"] for r in rows}


@router.get("/sign-offs", operation_id="listSignOffs")
async def list_sign_offs(request: Request, p: Principal = Depends(permit("sign_off.read")),
                         flag_id: Annotated[str | None, Query(pattern=FLT)] = None,
                         work_order_id: Annotated[str | None, Query(pattern=WO)] = None):
    """A fault's or a work order's sign-offs, oldest first; `superseded_by` marks corrected ones."""
    if (flag_id is None) == (work_order_id is None):
        raise ApiError(422, "invalid_request", "give flag_id or work_order_id")
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            f"SELECT {COLS} FROM app.sign_off WHERE " + ("flag_id = %s" if flag_id else "work_order_id = %s")
            + " ORDER BY signed_at, id", (flag_id or work_order_id,))).fetchall()
        later = await _superseded(conn, [r["id"] for r in rows])
    return {"sign_offs": [view(r, later.get(r["id"])) for r in rows]}


@router.get("/sign-offs/{sign_off_id}", operation_id="getSignOff")
async def get_sign_off(sign_off_id: SignOffId, request: Request, p: Principal = Depends(permit("sign_off.read"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(f"SELECT {COLS} FROM app.sign_off WHERE id = %s", (sign_off_id,))).fetchone()
        if row is None:
            raise not_found("no such sign-off")
        later = await _superseded(conn, [row["id"]])
    return view(row, later.get(row["id"]))

