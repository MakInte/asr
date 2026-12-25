"""The setup tool's API (plan phase 1.6; setup.py, migration 0024)."""

from __future__ import annotations

import io
import json
import uuid

import pytest
from jsonschema import Draft202012Validator
from openpyxl import Workbook

from fieldvoice_api.setup import TemplateBody

from .conftest import SCHEMAS, Caller

RUN = uuid.uuid4().hex[:6]
TEMPLATE_SCHEMA = Draft202012Validator(json.loads((SCHEMAS / "template.schema.json").read_text()))
EXAMPLE = json.loads((SCHEMAS / "examples" / "templates" / "safe-to-reenergize.json").read_text())

BAD = [
    {"items": []},
    {"items": [{"id": "x", "text": "X", "kind": "choice"}]},
    {"items": [{"id": "x", "text": "X", "kind": "check", "choices": ["a", "b"]}]},
    {"items": [{"id": "x", "text": "X", "kind": "text", "unit": "ft"}]},
    {"items": [{"id": "X!", "text": "X", "kind": "check"}]},
    {"items": [{"id": "x", "text": "X", "kind": "signature"}]},
    {"items": [{"id": "x", "text": "X", "kind": "check"}], "audio": "x"},
    {"items": [{"id": "x", "text": "X", "kind": "choice", "choices": ["a", "a"]}]},
]


@pytest.fixture
def admin_(client):
    return Caller(client, org="A", roles=("admin",))


# ---- the model and the schema agree -----------------------------------------------------------------------

def test_the_template_model_accepts_what_the_schema_accepts():
    TEMPLATE_SCHEMA.validate(EXAMPLE)
    assert TemplateBody.model_validate(EXAMPLE).model_dump(exclude_none=True) == {
        **EXAMPLE, "items": [{"required": True, **i} for i in EXAMPLE["items"]]}


@pytest.mark.parametrize("bad", BAD)
def test_the_template_model_refuses_what_the_schema_refuses(bad):
    assert list(TEMPLATE_SCHEMA.iter_errors(bad))
    with pytest.raises(ValueError):
        TemplateBody.model_validate(bad)


def test_duplicate_item_ids_are_refused_by_the_model():
    dup = {"items": [{"id": "x", "text": "X", "kind": "check"}, {"id": "x", "text": "Y", "kind": "check"}]}
    with pytest.raises(ValueError, match="unique"):
        TemplateBody.model_validate(dup)


# ---- templates ----------------------------------------------------------------------------------------------

def test_saving_a_template_makes_a_new_version_and_the_result_validates(client, admin_):
    code = f"safe_{RUN}"
    r = client.post(f"/api/v1/setup/templates/{code}", headers=admin_.read,
                    json={"kind": "checklist", "name": "Safe to Re-Energize", "body": EXAMPLE})
    assert r.status_code == 201 and r.json()["version"] == 1, r.text
    TEMPLATE_SCHEMA.validate(r.json()["body"])           # what's stored is what the phone will get
    changed = {**EXAMPLE, "items": EXAMPLE["items"][:3]}
    r = client.post(f"/api/v1/setup/templates/{code}", headers=admin_.read,
                    json={"kind": "checklist", "name": "Safe to Re-Energize", "body": changed})
    assert r.json()["version"] == 2
    assert len(client.get(f"/api/v1/setup/templates/{code}", headers=admin_.read).json()["body"]["items"]) == 3
    v1 = client.get(f"/api/v1/setup/templates/{code}", headers=admin_.read, params={"version": 1}).json()
    assert len(v1["body"]["items"]) == len(EXAMPLE["items"])
    r = client.post(f"/api/v1/setup/templates/{code}", headers=admin_.read,
                    json={"kind": "checklist", "name": "Bad", "body": BAD[1]})
    assert (r.status_code, r.json()["code"]) == (422, "invalid_template")
    assert r.json()["errors"][0]["pointer"].startswith("/items/0")
    worker = Caller(client, org="A")
    r = client.post(f"/api/v1/setup/templates/{code}", headers=worker.read,
                    json={"kind": "checklist", "name": "X", "body": EXAMPLE})
    assert r.status_code == 403
    assert client.get(f"/api/v1/setup/templates/{code}", headers=worker.read).status_code == 200


# ---- lists --------------------------------------------------------------------------------------------------

def test_lists_take_only_their_own_attributes(client, admin_):
    put = lambda lst, code, body: client.put(f"/api/v1/setup/lists/{lst}/{code}", headers=admin_.read, json=body)  # noqa: E731
    assert put("hazard_type", f"tree_{RUN}", {"name": "Tree on line", "attrs": {"spoken": "tree on the line"}}).status_code == 200
    assert put("hazard_type", f"wire_{RUN}", {"name": "Wire down", "attrs": {
        "spoken": "wire down, line down", "severity": "critical", "safety": "yes"}}).status_code == 200
    assert put("circuit", f"C11_{RUN}", {"name": "Circuit 11", "attrs": {"aliases": ["eleven", "north feeder"]}}).status_code == 200
    r = put("asset_id_format", f"pole_{RUN}", {"name": "Pole", "attrs": {"pattern": r"P-\d{4,6}", "example": "P-1001"}})
    assert r.status_code == 200, r.text
    for lst, attrs, why in (("asset_id_format", {"pattern": r"P-\d{4}", "example": "Q-1"}, "doesn't match"),
                            ("asset_id_format", {"pattern": "P-(", "example": "P-("}, "not a regular"),
                            ("asset_id_format", {"pattern": "P"}, "needs a pattern and an example"),
                            ("circuit", {"aliases": "eleven"}, "aliases"),
                            ("damage_code", {"colour": "red"}, "take only"),
                            ("hazard_type", {"severity": "dire"}, "severity is one of"),
                            ("hazard_type", {"safety": "true"}, "safety is yes or no"),
                            ("hazard_type", {"network": "water"}, "network is electrical, gas or building"),
                            ("hazard_type", {"repair_hours": "soon"}, "repair_hours is a number"),
                            ("hazard_type", {"repair_hours": "0"}, "repair_hours is a number")):
        r = put(lst, f"bad_{RUN}", {"name": "X", "attrs": attrs})
        assert (r.status_code, r.json()["code"]) == (422, "invalid_attrs") and why in r.json()["detail"], (lst, r.text)
    assert client.get("/api/v1/setup/lists/colours", headers=admin_.read).status_code == 404
    assert put("damage_code", "no spaces", {"name": "X"}).status_code == 422
    items = client.get("/api/v1/setup/lists/circuit", headers=admin_.read).json()["items"]
    assert {"code": f"C11_{RUN}", "aliases": ["eleven", "north feeder"]} in [
        {"code": i["code"], "aliases": i["attrs"].get("aliases")} for i in items]


# ---- materials ----------------------------------------------------------------------------------------------

def xlsx(rows) -> bytes:
    wb = Workbook()
    for r in rows:
        wb.active.append(r)
    buf = io.BytesIO()
    wb.save(buf)
    return buf.getvalue()


def test_the_material_catalogue_uploads_as_a_spreadsheet(client, admin_):
    a, b, c = f"POLE-40-{RUN}", f"XFMR-25-{RUN}", f"WIRE-{RUN}"
    sheet = xlsx([["Code", "Name", "Unit", "Category"], [a, "40 ft class 3 pole", "each", "Poles"],
                  [b, "25 kVA transformer", "each", "Transformers"], [b, "again", "each", ""],
                  ["bad code!", "X", "each", ""], [c, "#2 ACSR", "", "Wire"]])
    r = client.post("/api/v1/setup/materials/upload", headers=admin_.read, content=sheet)
    assert r.status_code == 200, r.text
    assert r.json()["counts"] | {} == {"read": 5, "inserted": 2, "updated": 0, "unchanged": 0, "rejected": 3,
                                       "retired": 0}
    assert [x["row"] for x in r.json()["rejects"]] == [4, 5, 6]
    csv = f"code,name,unit,category\n{a},40 ft class 3 pole,each,Poles\n{b},25 kVA pad-mount transformer,each,Transformers\n"
    r = client.post("/api/v1/setup/materials/upload", headers=admin_.read, content=csv.encode())
    assert (r.json()["counts"]["unchanged"], r.json()["counts"]["updated"]) == (1, 1)
    r = client.post("/api/v1/setup/materials/upload", headers=admin_.read, content=b"sku,desc\nx,y\n")
    assert (r.status_code, r.json()["code"]) == (422, "invalid_spreadsheet")
    worker = Caller(client, org="A")
    assert client.post("/api/v1/setup/materials/upload", headers=worker.read, content=csv.encode()).status_code == 403
    r = client.put(f"/api/v1/setup/materials/{c}", headers=admin_.read, json={"name": "#2 ACSR", "unit": "ft"})
    assert r.status_code == 200
    codes = {m["code"]: m for m in client.get("/api/v1/setup/materials", headers=worker.read).json()["materials"]}
    assert codes[c]["unit"] == "ft" and codes[b]["name"] == "25 kVA pad-mount transformer"


def test_a_material_may_carry_a_unit_cost(client, admin_):
    a, b, c = f"COST-A-{RUN}", f"COST-B-{RUN}", f"COST-C-{RUN}"
    sheet = (f"code,name,unit,unit_cost\n{a},40 ft pole,each,\"$1,250.50\"\n{b},Crossarm,each,\n"
             f"{c},Fuse,each,cheap\n")
    r = client.post("/api/v1/setup/materials/upload", headers=admin_.read, content=sheet.encode())
    assert r.status_code == 200, r.text
    assert (r.json()["counts"]["inserted"], [x["code"] for x in r.json()["rejects"]]) == (2, [c])
    r = client.put(f"/api/v1/setup/materials/{b}", headers=admin_.read,
                   json={"name": "Crossarm", "unit": "each", "unit_cost": 89.99})
    assert r.status_code == 200 and r.json()["unit_cost"] == 89.99
    assert client.put(f"/api/v1/setup/materials/{c}", headers=admin_.read,
                      json={"name": "Fuse", "unit": "each", "unit_cost": -1}).status_code == 400
    codes = {m["code"]: m for m in client.get("/api/v1/setup/materials", headers=admin_.read).json()["materials"]}
    assert (codes[a]["unit_cost"], codes[b]["unit_cost"]) == (1250.5, 89.99)
    r = client.put(f"/api/v1/setup/materials/{b}", headers=admin_.read, json={"name": "Crossarm", "unit": "each"})
    assert r.json()["unit_cost"] is None   # PUT replaces: no cost given is an unknown cost


# ---- the catalogue ------------------------------------------------------------------------------------------

def test_the_phone_syncs_the_catalogue_and_gets_304_until_it_changes(client, admin_):
    worker = Caller(client, org="A")
    first = client.get("/api/v1/setup/catalogue", headers=worker.read)
    assert first.status_code == 200 and set(first.json()["lists"]) == {"hazard_type", "damage_code", "circuit",
                                                                       "asset_id_format"}
    etag = first.headers["ETag"]
    assert client.get("/api/v1/setup/catalogue", headers={**worker.read, "If-None-Match": etag}).status_code == 304
    client.put(f"/api/v1/setup/lists/damage_code/D{RUN}", headers=admin_.read, json={"name": "Broken crossarm"})
    again = client.get("/api/v1/setup/catalogue", headers={**worker.read, "If-None-Match": etag})
    assert again.status_code == 200 and again.headers["ETag"] != etag
    assert f"D{RUN}" in [i["code"] for i in again.json()["lists"]["damage_code"]]
    for t in again.json()["templates"]:
        TEMPLATE_SCHEMA.validate(t["body"])
    client.put(f"/api/v1/setup/lists/damage_code/D{RUN}", headers=admin_.read, json={"name": "Broken crossarm",
                                                                                     "active": False})
    gone = client.get("/api/v1/setup/catalogue", headers=worker.read).json()
    assert f"D{RUN}" not in [i["code"] for i in gone["lists"]["damage_code"]]


def test_an_org_without_lists_gets_the_hazards_extraction_uses_and_the_starting_damage_codes():
    from fieldvoice_api.pipeline.extract import DEFAULT_HAZARDS
    from fieldvoice_api.setup import with_defaults

    empty = with_defaults({"hazard_type": [], "damage_code": [], "circuit": [], "asset_id_format": []})
    assert [h["code"] for h in empty["hazard_type"]] == [h.code for h in DEFAULT_HAZARDS]
    wire = empty["hazard_type"][0]
    assert wire["attrs"] == {"spoken": "wire down, wires down, line down, lines down, downed wire, conductor down, "
                                       "conductor on the ground", "severity": "critical", "safety": "yes", "default": True}
    assert [d["name"] for d in empty["damage_code"]] == ["Broken pole", "Downed wire", "Crossarm", "Transformer",
                                                         "Tree or vegetation"]
    own = {"code": "x", "name": "X", "attrs": {}, "sort": 0}
    kept = with_defaults({"hazard_type": [own], "damage_code": [own], "circuit": [], "asset_id_format": []})
    assert kept["hazard_type"] == [own] and kept["damage_code"] == [own]


def test_a_setup_change_tells_the_phones_to_fetch_the_catalogue(client, admin_, superuser):
    def head():
        return superuser.execute("SELECT coalesce(max(seq), 0) FROM app.event").fetchone()[0]

    before = head()
    r = client.put(f"/api/v1/setup/materials/EVT{RUN}", headers=admin_.read, json={"name": "Event test", "unit": "each"})
    assert r.status_code == 200, r.text
    org = superuser.execute("SELECT org_id FROM app.material_item WHERE code = %s", (f"EVT{RUN}",)).fetchone()[0]
    rows = superuser.execute("SELECT audience, type FROM app.event WHERE org_id = %s AND seq > %s ORDER BY seq",
                             (org, before)).fetchall()
    assert [tuple(x) for x in rows] == [("device", "catalogue")]
