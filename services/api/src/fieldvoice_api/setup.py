"""The setup tool's API (plan phase 1.6, SRV-CFG-4, T6.32): what an admin configures for their utility
without a developer. The screens come later (plan 4.9, the user's frontend); this is everything they call.

* Lists (`/setup/lists/{list}`): hazard types, damage codes, circuit names (with spoken aliases) and asset
  id formats (a regular expression and an example per asset type). Items are deactivated, never deleted.
* Materials (`/setup/materials`): the catalogue crews report usage from, one at a time or uploaded as a
  spreadsheet (CSV or .xlsx: code, name, unit, category, active).
* Templates (`/setup/templates`): checklists and briefings. A template body must validate against
  `schemas/template.schema.json` (the `TemplateBody` model below mirrors it; a test holds them together).
  Saving makes a new version; old versions stay, since sign-offs name the version they answered.
* `GET /setup/catalogue`: all of it, active items only, with an ETag, for the phone to sync for offline use.

Every change is in the audit log.
"""

from __future__ import annotations

import csv
import hashlib
import io
import re
from decimal import Decimal
from typing import Annotated, Any, Literal

from fastapi import APIRouter, Depends, Request, Response
from pydantic import (BaseModel, ConfigDict, Field, StringConstraints, field_serializer, field_validator,
                      model_validator)

from . import audit, events
from .access import permit
from .db import Principal
from .digest import jcs
from .problems import ApiError, not_found

router = APIRouter(tags=["setup"])

LISTS = ("hazard_type", "damage_code", "circuit", "asset_id_format")
CODE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$")
TEMPLATE_CODE = re.compile(r"^[a-z][a-z0-9_]{0,47}$")


# ---- templates: the model of schemas/template.schema.json --------------------------------------------------

Id = Annotated[str, StringConstraints(pattern=r"^[a-z][a-z0-9_]{0,47}$")]


class TemplateItem(BaseModel):
    model_config = ConfigDict(extra="forbid")
    id: Id
    text: str = Field(min_length=1, max_length=300)
    spoken: str | None = Field(None, min_length=1, max_length=300)
    kind: Literal["check", "yes_no", "text", "number", "choice", "photo"]
    required: bool = True
    choices: list[Annotated[str, StringConstraints(min_length=1, max_length=100)]] | None = Field(
        None, min_length=2, max_length=20)
    unit: str | None = Field(None, min_length=1, max_length=20)
    min: float | None = None
    max: float | None = None

    @model_validator(mode="after")
    def _kind(self):
        if (self.kind == "choice") != (self.choices is not None):
            raise ValueError("choices go with kind choice, and only with it")
        if self.choices is not None and len(set(self.choices)) != len(self.choices):
            raise ValueError("choices must be different")
        if self.kind != "number" and (self.unit is not None or self.min is not None or self.max is not None):
            raise ValueError("unit, min and max go with kind number")
        if self.min is not None and self.max is not None and self.min > self.max:
            raise ValueError("min is above max")
        return self


class TemplateBody(BaseModel):
    model_config = ConfigDict(extra="forbid")
    intro: str | None = Field(None, max_length=1000)
    items: list[TemplateItem] = Field(min_length=1, max_length=100)

    @field_validator("items")
    @classmethod
    def _unique(cls, items: list[TemplateItem]) -> list[TemplateItem]:
        ids = [i.id for i in items]
        if len(set(ids)) != len(ids):
            raise ValueError("item ids must be unique")
        return items


def _errors(e) -> list[dict[str, str]]:
    return [{"pointer": "/" + "/".join(str(p) for p in err["loc"]), "message": err["msg"]} for err in e.errors()]


# ---- lists --------------------------------------------------------------------------------------------------

class ListItem(BaseModel):
    model_config = ConfigDict(extra="forbid")
    name: str = Field(min_length=1, max_length=200)
    attrs: dict[str, Any] = Field(default_factory=dict)
    active: bool = True
    sort: int = Field(0, ge=-1000, le=1000)


def check_attrs(list_: str, code: str, attrs: dict[str, Any]) -> dict[str, Any]:
    """Per list: what `attrs` may hold. Unknown keys are refused, so a typo doesn't silently do nothing."""
    allowed = {"hazard_type": {"spoken", "severity", "safety", "repair_hours", "network"}, "damage_code": {"description"}, "circuit": {"aliases", "substation"},
               "asset_id_format": {"pattern", "example"}}[list_]
    if extra := set(attrs) - allowed:
        raise ApiError(422, "invalid_attrs", f"{list_} items take only {', '.join(sorted(allowed))}: not "
                       f"{', '.join(sorted(extra))}")
    for k, v in attrs.items():
        if k == "aliases":
            if not (isinstance(v, list) and len(v) <= 20 and all(isinstance(a, str) and 0 < len(a) <= 100 for a in v)):
                raise ApiError(422, "invalid_attrs", "aliases is a list of up to 20 names")
        elif not (isinstance(v, str) and 0 < len(v) <= 500):
            raise ApiError(422, "invalid_attrs", f"{k} is a string of up to 500 characters")
    if list_ == "hazard_type":
        if attrs.get("severity", "medium") not in ("info", "low", "medium", "high", "critical"):
            raise ApiError(422, "invalid_attrs", "severity is one of info, low, medium, high, critical")
        if attrs.get("safety", "no") not in ("yes", "no"):
            raise ApiError(422, "invalid_attrs", "safety is yes or no (a safety hazard alerts at once)")
        if attrs.get("network", "electrical") not in ("electrical", "gas", "building"):
            raise ApiError(422, "invalid_attrs", "network is electrical, gas or building (what the console's switch shows)")
        if "repair_hours" in attrs:   # the typical repair time, for prioritization (plan 4.5)
            try:
                hours = float(attrs["repair_hours"])
            except ValueError:
                hours = -1
            if not 0.1 <= hours <= 240:
                raise ApiError(422, "invalid_attrs", "repair_hours is a number of hours from 0.1 to 240")
    if list_ == "asset_id_format":
        if "pattern" not in attrs or "example" not in attrs:
            raise ApiError(422, "invalid_attrs", "an asset id format needs a pattern and an example")
        if len(attrs["pattern"]) > 200:
            raise ApiError(422, "invalid_attrs", "the pattern is longer than 200 characters")
        try:
            rx = re.compile(attrs["pattern"])
        except re.error as e:
            raise ApiError(422, "invalid_attrs", f"the pattern is not a regular expression: {e}") from e
        if not rx.fullmatch(attrs["example"]):
            raise ApiError(422, "invalid_attrs", "the example doesn't match the pattern")
    return attrs


def _list(list_: str) -> str:
    if list_ not in LISTS:
        raise not_found("no such list")
    return list_


@router.get("/setup/lists/{list_name}", operation_id="getSetupList")
async def get_list(list_name: str, request: Request, p: Principal = Depends(permit("setup.read"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            "SELECT code, name, attrs, active, sort, updated_at FROM app.code_list_item "
            "WHERE org_id = %s AND list = %s ORDER BY sort, code", (p.org_id, _list(list_name)))).fetchall()
    return {"list": list_name, "items": rows}


@router.put("/setup/lists/{list_name}/{code}", operation_id="putSetupListItem")
async def put_list_item(list_name: str, code: str, body: ListItem, request: Request,
                        p: Principal = Depends(permit("setup.manage"))):
    """Adds or changes one item. `active: false` retires it (old reports still show its name)."""
    _list(list_name)
    if not CODE.match(code):
        raise ApiError(422, "invalid_code", "a code is letters, digits, _, . and -, up to 64")
    attrs = check_attrs(list_name, code, body.attrs)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(
            """INSERT INTO app.code_list_item (org_id, list, code, name, attrs, active, sort)
               VALUES (%s, %s, %s, %s, %s, %s, %s)
               ON CONFLICT (org_id, list, code) DO UPDATE SET name = EXCLUDED.name, attrs = EXCLUDED.attrs,
                 active = EXCLUDED.active, sort = EXCLUDED.sort, updated_at = now()
               RETURNING code, name, attrs, active, sort, updated_at""",
            (p.org_id, list_name, code, body.name, _json(attrs), body.active, body.sort))).fetchone()
        await audit.record(conn, p.org_id, str(p.user_id), "setup.list_item_set", f"{list_name}/{code}",
                           {"name": body.name, "active": body.active}, request.state.request_id)
        await events.emit(conn, p.org_id, "device", "catalogue")
    return row


# ---- materials ----------------------------------------------------------------------------------------------

class Material(BaseModel):
    model_config = ConfigDict(extra="forbid")
    name: str = Field(min_length=1, max_length=200)
    unit: str = Field(min_length=1, max_length=20)
    category: str | None = Field(None, max_length=100)
    active: bool = True
    unit_cost: Decimal | None = Field(None, ge=0, le=Decimal("9999999999.99"), decimal_places=2)  # US dollars

    @field_serializer("unit_cost")
    def _cost(self, v: Decimal | None) -> float | None:
        return None if v is None else float(v)


MATERIAL_CODE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$")
UPSERT_MATERIAL_SQL = """
INSERT INTO app.material_item AS m (org_id, code, name, unit, category, active, unit_cost)
VALUES (%s, %s, %s, %s, %s, %s, %s)
ON CONFLICT (org_id, code) DO UPDATE SET name = EXCLUDED.name, unit = EXCLUDED.unit, category = EXCLUDED.category,
  active = EXCLUDED.active, unit_cost = EXCLUDED.unit_cost
  WHERE (m.name, m.unit, m.category, m.active, m.unit_cost) IS DISTINCT FROM
        (EXCLUDED.name, EXCLUDED.unit, EXCLUDED.category, EXCLUDED.active, EXCLUDED.unit_cost)
RETURNING (xmax = 0) AS inserted"""


@router.get("/setup/materials", operation_id="listMaterials")
async def list_materials(request: Request, p: Principal = Depends(permit("setup.read"))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            "SELECT code, name, unit, category, active, unit_cost::float8 AS unit_cost FROM app.material_item "
            "WHERE org_id = %s ORDER BY code",
            (p.org_id,))).fetchall()
    return {"materials": rows}


@router.put("/setup/materials/{code}", operation_id="putMaterial")
async def put_material(code: str, body: Material, request: Request, p: Principal = Depends(permit("setup.manage"))):
    if not MATERIAL_CODE.match(code):
        raise ApiError(422, "invalid_code", "a material code is letters, digits, _, . and -, up to 64")
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        await conn.execute(UPSERT_MATERIAL_SQL, (p.org_id, code, body.name, body.unit, body.category, body.active,
                                                 body.unit_cost))
        await audit.record(conn, p.org_id, str(p.user_id), "setup.material_set", code,
                           {"active": body.active}, request.state.request_id)
        await events.emit(conn, p.org_id, "device", "catalogue")
    return {"code": code, **body.model_dump(mode="json")}


def read_sheet(data: bytes) -> list[dict[str, str]]:
    """Rows of a CSV or .xlsx (first sheet) as {lower-case header: text}."""
    if data[:2] == b"PK":
        from openpyxl import load_workbook

        try:
            ws = load_workbook(io.BytesIO(data), read_only=True, data_only=True).worksheets[0]
        except Exception as e:  # noqa: BLE001  # openpyxl raises many kinds for a bad file
            raise ApiError(400, "invalid_spreadsheet", "not a readable .xlsx file") from e
        rows = [["" if c is None else str(c).strip() for c in r] for r in ws.iter_rows(values_only=True)]
    else:
        try:
            text = data.decode("utf-8-sig")
        except UnicodeDecodeError as e:
            raise ApiError(400, "invalid_spreadsheet", "a CSV must be UTF-8") from e
        rows = [[c.strip() for c in r] for r in csv.reader(io.StringIO(text, newline=""))]
    rows = [r for r in rows if any(r)]
    if not rows:
        return []
    head = [h.lower() for h in rows[0]]
    return [dict(zip(head, r + [""] * (len(head) - len(r)), strict=False)) for r in rows[1:]]


@router.post("/setup/materials/upload", operation_id="uploadMaterials")
async def upload_materials(request: Request, p: Principal = Depends(permit("setup.manage")), full: bool = False):
    """The catalogue as a spreadsheet (the body: CSV or .xlsx) with columns code, name, unit and optionally
    category, active and unit_cost (US dollars; blank for unknown). Rows upsert on code; `full` retires codes the sheet doesn't list."""
    data = await request.body()
    if len(data) > 10 * 1024 * 1024:
        raise ApiError(413, "too_large", "a catalogue sheet is limited to 10 MiB")
    rows = read_sheet(data)
    if rows and not {"code", "name", "unit"} <= set(rows[0]):
        raise ApiError(422, "invalid_spreadsheet", "the first row must name the columns code, name and unit")
    counts = {"read": len(rows), "inserted": 0, "updated": 0, "unchanged": 0, "rejected": 0, "retired": 0}
    rejects, good, seen = [], [], set()
    for n, r in enumerate(rows, start=2):   # row 1 is the header
        code = r.get("code", "")
        active = r.get("active", "").lower() not in ("0", "false", "no", "n")
        try:
            m = Material(name=r.get("name", ""), unit=r.get("unit", ""), category=r.get("category") or None,
                         active=active, unit_cost=r.get("unit_cost", "").lstrip("$").replace(",", "") or None)
        except ValueError as e:
            m, why = None, str(e.errors()[0]["loc"][0]) + ": " + e.errors()[0]["msg"]  # type: ignore[attr-defined]
        if not MATERIAL_CODE.match(code):
            m, why = None, "code is letters, digits, _, . and -, up to 64"
        elif code in seen:
            m, why = None, "the same code appears earlier in the sheet"
        if m is None:
            counts["rejected"] += 1
            if len(rejects) < 200:
                rejects.append({"row": n, "code": code or None, "reason": why})
            continue
        seen.add(code)
        good.append((code, m))
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        for code, m in good:
            row = await (await conn.execute(UPSERT_MATERIAL_SQL, (p.org_id, code, m.name, m.unit, m.category,
                                                                  m.active, m.unit_cost))).fetchone()
            if row is None:
                counts["unchanged"] += 1
            else:
                counts["inserted" if row["inserted"] else "updated"] += 1
        if full:
            counts["retired"] = (await conn.execute(
                "UPDATE app.material_item SET active = false WHERE org_id = %s AND active AND NOT code = ANY (%s)",
                (p.org_id, list(seen)))).rowcount
        await audit.record(conn, p.org_id, str(p.user_id), "setup.materials_uploaded",
                           hashlib.sha256(data).hexdigest(), counts, request.state.request_id)
        await events.emit(conn, p.org_id, "device", "catalogue")
    return {"counts": counts, "rejects": rejects}


# ---- templates ----------------------------------------------------------------------------------------------

class TemplateIn(BaseModel):
    model_config = ConfigDict(extra="forbid")
    kind: Literal["checklist", "briefing"]
    name: str = Field(min_length=1, max_length=200)
    body: dict[str, Any]


LATEST_SQL = """
SELECT DISTINCT ON (code) code, version, kind, name, body, created_at FROM app.template
WHERE org_id = %s ORDER BY code, version DESC"""


@router.get("/setup/templates", operation_id="listTemplates")
async def list_templates(request: Request, p: Principal = Depends(permit("setup.read"))):
    """The newest version of every template."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(LATEST_SQL, (p.org_id,))).fetchall()
    return {"templates": rows}


@router.get("/setup/templates/{code}", operation_id="getTemplate")
async def get_template(code: str, request: Request, p: Principal = Depends(permit("setup.read")),
                       version: int | None = None):
    """The newest version, or `version`."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(
            "SELECT code, version, kind, name, body, created_at FROM app.template WHERE org_id = %s AND code = %s "
            "AND (%s::int IS NULL OR version = %s) ORDER BY version DESC LIMIT 1",
            (p.org_id, code, version, version))).fetchone()
    if row is None:
        raise not_found()
    return row


@router.post("/setup/templates/{code}", operation_id="saveTemplate", status_code=201)
async def save_template(code: str, body: TemplateIn, request: Request, p: Principal = Depends(permit("setup.manage"))):
    """Saves a new version. The body must validate against the template schema; 422 lists what doesn't."""
    if not TEMPLATE_CODE.match(code):
        raise ApiError(422, "invalid_code", "a template code is lower case letters, digits and _")
    try:
        tb = TemplateBody.model_validate(body.body)
    except ValueError as e:
        raise ApiError(422, "invalid_template", "the template doesn't match the template schema",
                       errors=_errors(e)) from e
    doc = tb.model_dump(exclude_none=True, exclude_defaults=False)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        await conn.execute("SELECT pg_advisory_xact_lock(hashtextextended(%s, 0))", (f"template:{p.org_id}:{code}",))
        row = await (await conn.execute(
            """INSERT INTO app.template (org_id, code, version, kind, name, body, created_by)
               SELECT %s, %s, coalesce(max(version), 0) + 1, %s, %s, %s, %s FROM app.template
               WHERE org_id = %s AND code = %s
               RETURNING code, version, kind, name, body, created_at""",
            (p.org_id, code, body.kind, body.name, _json(doc), p.user_id, p.org_id, code))).fetchone()
        await audit.record(conn, p.org_id, str(p.user_id), "setup.template_saved", f"{code}/{row['version']}",
                           {"kind": body.kind}, request.state.request_id)
        await events.emit(conn, p.org_id, "device", "catalogue")
    return row


# ---- the catalogue the phone syncs --------------------------------------------------------------------------

@router.get("/setup/catalogue", operation_id="getCatalogue")
async def catalogue(request: Request, response: Response, p: Principal = Depends(permit("setup.read"))):
    """Every active list item, active material and the newest version of each template, for offline use.
    Send the last `ETag` as `If-None-Match` to get 304 when nothing changed."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        items = await (await conn.execute(
            "SELECT list, code, name, attrs, sort FROM app.code_list_item WHERE org_id = %s AND active "
            "ORDER BY list, sort, code", (p.org_id,))).fetchall()
        materials = await (await conn.execute(
            "SELECT code, name, unit, category FROM app.material_item WHERE org_id = %s AND active ORDER BY code",
            (p.org_id,))).fetchall()
        templates = await (await conn.execute(
            "SELECT code, version, kind, name, body FROM (" + LATEST_SQL + ") t ORDER BY code", (p.org_id,))).fetchall()
    lists: dict[str, list] = {name: [] for name in LISTS}
    for it in items:
        lists[it.pop("list")].append(it)
    doc = {"lists": with_defaults(lists), "materials": materials, "templates": templates}
    etag = '"' + hashlib.sha256(jcs(doc)).hexdigest()[:32] + '"'
    if request.headers.get("if-none-match") == etag:
        return Response(status_code=304, headers={"ETag": etag})
    response.headers["ETag"] = etag
    return {**doc, "etag": etag}


#: The damage checklist's starting values (15 APP-FRM-2, "asset condition"), until an org sets up its own.
DEFAULT_DAMAGE_CODES = (("broken_pole", "Broken pole"), ("downed_wire", "Downed wire"), ("crossarm", "Crossarm"),
                        ("transformer", "Transformer"), ("vegetation", "Tree or vegetation"))


def with_defaults(lists: dict[str, list]) -> dict[str, list]:
    """An org with no hazard types gets the ones extraction uses for it (extract.DEFAULT_HAZARDS), and one with no
    damage codes the starting checklist, so the phone's forms offer what the server would read from speech.
    Defaults carry `"default": true` in attrs; an org's first item of its own replaces them all."""
    from .pipeline.extract import DEFAULT_HAZARDS

    out = dict(lists)
    if not out.get("hazard_type"):
        out["hazard_type"] = [
            {"code": h.code, "name": h.name, "sort": i,
             "attrs": {"spoken": ", ".join(h.spoken), "severity": h.severity, "safety": "yes" if h.safety else "no",
                       "default": True}}
            for i, h in enumerate(DEFAULT_HAZARDS)]
    if not out.get("damage_code"):
        out["damage_code"] = [{"code": c, "name": n, "sort": i, "attrs": {"default": True}}
                              for i, (c, n) in enumerate(DEFAULT_DAMAGE_CODES)]
    return out


def _json(v: Any) -> str:
    import json

    return json.dumps(v)
