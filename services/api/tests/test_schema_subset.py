"""Every schema the server sends to a model keeps to what llama.cpp enforces (Rscribe plan T7.3,
pipeline/schema_subset.py): llama.cpp drops the rest without saying so."""

from __future__ import annotations

import re
from pathlib import Path

import pytest
from jsonschema import Draft202012Validator

from fieldvoice_api.captions import SCHEMA as CAPTION_SCHEMA
from fieldvoice_api.digestdraft import schema as digest_schema
from fieldvoice_api.pipeline.extract import DEFAULT_HAZARDS, Circuit, HazardType, Material, Vocabulary, fields_schema
from fieldvoice_api.pipeline.extract_eval import load_vocab
from fieldvoice_api.protocols import ask_schema, cite_schema
from fieldvoice_api.recommend import NOTES_SCHEMA
from fieldvoice_api.pipeline.schema_subset import problems, validate

SRC = Path(__file__).resolve().parents[1] / "src" / "fieldvoice_api"
EVAL_VOCAB = Path(__file__).resolve().parents[3] / "evals" / "extract" / "vocab" / "default.json"

VOCABS = {
    "built-in hazards only": Vocabulary(),
    "the eval set's utility": load_vocab(EVAL_VOCAB),
    "an org's own lists": Vocabulary(
        hazards=(*DEFAULT_HAZARDS, HazardType("gas_smell", "Gas smell", ("smell gas",), "critical", True)),
        materials=(Material("INS-15", "Insulator", "each"),), circuits=(Circuit("CKT-11", "Circuit 11"),),
        id_formats={"pole": r"P-\d{4}"}),
}

#: Every schema sent to a model, by the file that sends it. A new `response_format` elsewhere fails
#: `test_no_model_call_escapes_this_file` until its schemas are listed here.
MODEL_SCHEMAS = {
    "pipeline/extract.py": [fields_schema(v) for v in VOCABS.values()],
    "recommend.py": [NOTES_SCHEMA],
    "protocols.py": [cite_schema(["c1", "c2", "c3"]), ask_schema(["c1"]), cite_schema([])],
    "captions.py": [CAPTION_SCHEMA],
    "digestdraft.py": [digest_schema(1), digest_schema(17)],
}


@pytest.mark.parametrize("schema", [s for ss in MODEL_SCHEMAS.values() for s in ss])
def test_every_model_schema_is_in_the_subset(schema):
    assert problems(schema) == []
    Draft202012Validator.check_schema(schema)


def test_no_model_call_escapes_this_file():
    senders = {str(p.relative_to(SRC)) for p in SRC.rglob("*.py") if re.search(r"[\"']response_format[\"']", p.read_text())}
    assert senders == set(MODEL_SCHEMAS)


@pytest.mark.parametrize(("schema", "says"), [
    ({"type": "array", "prefixItems": [{"type": "string"}]}, "prefixItems"),
    ({"type": "object", "properties": {"a": {"type": "string"}}, "additionalProperties": False,
      "anyOf": [{"required": ["a"]}]}, "properties beside anyOf"),
    ({"type": "number", "minimum": 0}, "non-integer type"),
    ({"type": "integer", "maximum": 2.5}, "must be an integer"),
    ({"$ref": "#/$defs/x"}, "$ref"),
    ({"type": "string", "format": "date-time"}, "format"),
    ({"type": "object", "patternProperties": {"^x": {}}}, "patternProperties"),
    ({"type": "string", "pattern": "P-\\d+"}, "not anchored"),
    ({"type": "string", "pattern": "^P-\\d+"}, "not anchored"),
    ({"type": "array", "uniqueItems": True}, "uniqueItems"),
    ({"type": "array", "contains": {"const": 1}}, "contains"),
    ({"not": {"type": "null"}}, "not"),
    ({"if": {}, "then": {}, "else": {}}, "if/then/else"),
    ({"type": "object", "properties": {"a": {"type": "string"}}}, "additionalProperties: false"),
    ({"type": "object", "properties": {"a": {"format": "uuid"}}, "additionalProperties": False}, "$.a: format"),
    ({"type": "string", "x-thing": 1}, "unknown keyword"),
])
def test_what_llama_cpp_would_drop_is_named(schema, says):
    assert any(says in p for p in problems(schema)), problems(schema)


def test_the_validator_checks_what_the_subset_allows():
    s = fields_schema(VOCABS["the eval set's utility"])
    ok = {"hazard": "wire_down", "severity": "critical", "safety_hazard": True, "asset_type": "pole",
          "asset_id": "P-1043", "circuit": "F12", "energized": "yes", "customers_out": None,
          "materials": [{"code": "XARM8", "quantity": 2}], "summary": "Wire down.",
          "dispatcher_headline": "Wire down at P-1043", "location_phrases": ["Maple Street"],
          "location_confidence": "exact", "road_access": "blocked", "crew_type_needed": "line",
          "equipment_needed": ["bucket truck"], "related_mentions": [], "notes_for_others": None,
          "photo_refs": [{"photo": 2, "about": "the broken crossarm"}]}
    assert validate(s, ok) == []
    assert Draft202012Validator(s).is_valid(ok)
    for bad in ({"hazard": "volcano"}, {"severity": None}, {"safety_hazard": 1}, {"asset_id": ""},
                {"asset_id": "P" * 41}, {"customers_out": 2.5}, {"customers_out": False},
                {"materials": [{"code": "XARM8"}]}, {"materials": [{"code": "XARM8", "quantity": 2, "x": 1}]},
                {"materials": [{"code": "XARM8", "quantity": 1}] * 21}, {"summary": 7},
                {"dispatcher_headline": "x" * 81}, {"road_access": "muddy"}, {"crew_type_needed": None},
                {"equipment_needed": [""]}, {"photo_refs": [{"photo": 0, "about": ""}]},
                {"photo_refs": [{"photo": 1}]}, {"notes_for_others": 3}, {"location_phrases": ["x" * 121]}):
        doc = ok | bad
        assert validate(s, doc), bad
        assert not Draft202012Validator(s).is_valid(doc), bad   # the same verdict as a full validator
