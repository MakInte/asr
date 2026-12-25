"""Extraction (plan 2.2, pipeline/extract.py): the rule extractor, the local model's answers, and the merge
that lets the model raise severity but never lower it. The "model" here is a stub HTTP server on
127.0.0.1 speaking vLLM's OpenAI-compatible API; nothing leaves the machine."""

from __future__ import annotations

import asyncio
import json
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer

import pytest
from jsonschema import Draft202012Validator

from fieldvoice_api.pipeline.extract import (Circuit, Extraction, ExtractorUnavailable, HazardType, LlmExtractor,
                                             Material, RuleExtractor, Vocabulary, _material_names, fields_schema,
                                             ground, merge, photo_mentions)
from fieldvoice_api.pipeline.schema_subset import problems

VOCAB = Vocabulary(materials=(Material("XARM8", "Crossarm, 8 ft", "each", _material_names("Crossarm, 8 ft")),
                              Material("INS-15", "Insulator, 15 kV", "each", _material_names("Insulator, 15 kV"))),
                   circuits=(Circuit("CKT-11", "Circuit 11", ("eleven",)),), id_formats={"pole": r"P-\d{4}"})


def rules(text, vocab=VOCAB) -> Extraction:
    return RuleExtractor().run(text, vocab)


def test_material_names_are_said_the_way_crews_say_them():
    assert set(_material_names("Crossarm, 8 ft fiberglass")) == {"crossarm", "crossarms", "cross arm", "cross arms"}
    assert _material_names("25 kVA transformer") == ("transformer", "transformers")


def test_rules_read_a_routine_report():
    e = rules("pole p one zero zero one is leaning toward the road, we need two cross arms and three insulators, "
              "about one hundred twenty customers are out")
    assert (e.severity, e.safety) == ("medium", False)
    f = e.fields
    assert (f["hazard"], f["asset_type"], f["asset_id"], f["customers_out"], f["energized"]) == (
        "leaning_pole", "pole", "P1001", 120, "unknown")
    assert [(m["code"], m["quantity"]) for m in f["materials"]] == [("XARM8", 2), ("INS-15", 3)]
    assert e.evidence["asset_id"] == "p one zero zero one" and e.evidence["materials/0"] == "two cross arms"


def test_rules_take_the_gravest_hazard_and_the_equipment_not_the_circuit():
    e = rules("tree on the line on circuit eleven, wire down at pole P-1002, still energized and sparking")
    assert (e.fields["hazard"], e.severity, e.safety) == ("wire_down", "critical", True)
    assert (e.fields["asset_type"], e.fields["asset_id"], e.fields["circuit"]) == ("pole", "P1002", "CKT-11")
    assert e.fields["energized"] == "yes"


def test_a_material_without_a_spoken_quantity_gets_none():
    (m,) = rules("replaced the crossarm on pole p one zero zero one").fields["materials"]
    assert m == {"code": "XARM8", "name": "Crossarm, 8 ft", "unit": "each"}


def test_an_orgs_own_hazard_types_replace_the_defaults():
    vocab = Vocabulary(hazards=(HazardType("gas_smell", "Gas smell", ("smell gas", "gas leak"), "high", True),))
    e = rules("I smell gas near the meter", vocab)
    assert (e.fields["hazard"], e.severity, e.safety, e.fields["asset_type"]) == ("gas_smell", "high", True, "meter")
    assert "hazard" not in rules("pole is leaning", vocab).fields


def answer(**over) -> dict:
    """A model answer inside the schema: every field, null when not said."""
    return {"hazard": None, "severity": "low", "safety_hazard": False, "asset_type": None, "asset_id": None,
            "circuit": None, "energized": "unknown", "customers_out": None, "materials": [], "summary": "ok",
            "dispatcher_headline": None, "location_phrases": [], "location_confidence": "none", "road_access": "unknown",
            "crew_type_needed": "unknown", "equipment_needed": [], "related_mentions": [], "notes_for_others": None,
            "photo_refs": []} | over


def test_the_model_answers_inside_a_closed_schema_in_the_subset_every_runtime_enforces():
    schema = fields_schema(VOCAB)
    Draft202012Validator.check_schema(schema)
    assert problems(schema) == []
    assert schema["properties"]["materials"]["items"]["properties"]["code"] == {"enum": ["XARM8", "INS-15"]}
    assert set(schema["required"]) == set(schema["properties"])
    out = LlmExtractor("http://127.0.0.1:9/v1", "m").parse(json.dumps(answer(
        asset_type="pole", asset_id="p-1001", materials=[{"code": "XARM8", "quantity": 2}], summary="Leaning pole.")),
        VOCAB)
    assert out.fields == {"asset_type": "pole", "asset_id": "P1001", "energized": "unknown", "safety_hazard": False,
                          "materials": [{"code": "XARM8", "name": "Crossarm, 8 ft", "quantity": 2, "unit": "each"}],
                          "summary": "Leaning pole."}
    with pytest.raises(ExtractorUnavailable, match="isn't JSON"):
        LlmExtractor("http://127.0.0.1:9/v1", "m").parse("not json", VOCAB)


@pytest.mark.parametrize("bad", [
    {"hazard": "alien_invasion"}, {"energized": "maybe"}, {"customers_out": True}, {"customers_out": -3},
    {"materials": [{"code": "GOLD", "quantity": 9}]}, {"materials": [{"code": "XARM8", "quantity": 0}]},
    {"materials": [{"code": "XARM8", "quantity": 1.5}]}, {"asset_id": "P-1001; DROP"}, {"asset_id": "NORTH"},
    {"asset_id": "ONEOHFOURSEVEN"}, {"extra": 1},
    {"summary": "x" * 301}])
def test_an_answer_outside_the_schema_is_refused_whole_and_the_rules_stand(bad):
    """A runtime that can't enforce part of a schema drops it silently (schema_subset.py): the server checks."""
    with pytest.raises(ExtractorUnavailable, match="doesn't fit the schema"):
        LlmExtractor("http://127.0.0.1:9/v1", "m").parse(json.dumps(answer(**bad)), VOCAB)
    missing = answer()
    del missing["circuit"]
    with pytest.raises(ExtractorUnavailable, match="missing circuit"):
        LlmExtractor("http://127.0.0.1:9/v1", "m").parse(json.dumps(missing), VOCAB)


def test_without_a_catalogue_the_model_can_name_no_materials():
    schema = fields_schema(Vocabulary())
    assert schema["properties"]["materials"] == {"type": "array", "maxItems": 0} and problems(schema) == []


def test_the_model_raises_severity_but_never_lowers_it_nor_clears_a_safety_hazard():
    base = rules("wire down at pole p one zero zero one")
    calm = Extraction({"energized": "unknown", "safety_hazard": False, "summary": "fine"}, "low", False, {}, "llm:m")
    m = merge(base, calm)
    assert (m.severity, m.safety, m.fields["safety_hazard"], m.fields["hazard"]) == ("critical", True, True, "wire_down")
    assert m.source == "rules+llm:m" and m.fields["summary"] == "fine"
    up = merge(rules("pole is leaning"), Extraction({"hazard": "pole_down"}, "high", True, {}, "llm:m"))
    assert (up.severity, up.safety, up.fields["hazard"]) == ("high", True, "pole_down")


def test_the_model_never_puts_a_hazard_below_the_orgs_own_rule_for_it():
    """The T7.3 eval run had Qwen3-8B call a wire down "high"; the org's list says critical."""
    llm = LlmExtractor("http://127.0.0.1:9/v1", "m")
    assert llm.parse(json.dumps(answer(hazard="wire_down", severity="high")), VOCAB).severity == "critical"
    assert llm.parse(json.dumps(answer(hazard="leaning_pole", severity="high")), VOCAB).severity == "high"
    assert llm.parse(json.dumps(answer(severity="medium")), VOCAB).severity == "medium"


@pytest.mark.parametrize(("text", "asset_id", "kept"), [
    ("pole P-1043 on maple", "P1043", True),
    ("poll p one oh four three", "P1043", True),
    ("broken pull p fifty one fifty snapped", "P5150", True),
    ("streetlight out at poll p sixty ten", "P6010", True),
    ("pole p twenty three oh one leaning", "P2301", True),
    ("wire down on maple street", "P1043", False),            # made up
    ("customers out on circuit eleven, three hundred", "300", False),
    ("trouble on circuit eleven, number eleven", "CKT11", False),  # the circuit, not an asset
])
def test_an_id_the_scouter_never_said_is_dropped_and_the_rules_one_stands(text, asset_id, kept):
    ex = ground(Extraction({"asset_id": asset_id}, "low", False, {}, "llm:m"), text, VOCAB)
    assert ("asset_id" in ex.fields) is kept


def test_a_circuit_the_scouter_never_named_is_dropped():
    """Qwen3-8B filled "NORTH" in as the circuit of reports naming none (T7.3 eval run)."""
    vocab = Vocabulary(circuits=(Circuit("F7", "Feeder 7", ("feeder seven",)), Circuit("NORTH", "North Main")))
    said = [ground(Extraction({"circuit": c}, "low", False, {}, "llm:m"), t, vocab).fields.get("circuit")
            for t, c in [("everything fine on circus seven", "F7"),      # misheard, still named
                         ("out on north main past the school", "NORTH"),
                         ("pole on maple street, wire down", "NORTH"),
                         ("pole on maple street, wire down", "F7")]]
    assert said == ["F7", "NORTH", None, None]


class _Vllm(BaseHTTPRequestHandler):
    answer = "{}"
    seen: list = []

    def do_POST(self):  # noqa: N802
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        _Vllm.seen.append((self.path, body))
        out = json.dumps({"choices": [{"message": {"content": _Vllm.answer}}]}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(out)))
        self.end_headers()
        self.wfile.write(out)

    def log_message(self, *a):
        pass


@pytest.fixture
def vllm():
    srv = HTTPServer(("127.0.0.1", 0), _Vllm)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    _Vllm.seen.clear()
    yield f"http://127.0.0.1:{srv.server_address[1]}/v1"
    srv.shutdown()


def test_the_local_model_is_asked_for_schema_guided_json(vllm):
    _Vllm.answer = json.dumps(answer(hazard="tree_on_line", severity="high", energized="no",
                                     summary="Tree on line, de-energized."))
    out = asyncio.run(LlmExtractor(vllm, "Qwen/Qwen3-8B").extract("tree on the line, it's dead", VOCAB))
    (path, body), = _Vllm.seen
    assert path == "/v1/chat/completions" and body["model"] == "Qwen/Qwen3-8B" and body["temperature"] == 0
    assert body["response_format"]["type"] == "json_schema"
    assert body["response_format"]["json_schema"]["schema"] == fields_schema(VOCAB)
    assert "XARM8 (Crossarm, 8 ft, each)" in body["messages"][0]["content"]
    assert "wire_down (Wire down, usually critical)" in body["messages"][0]["content"]
    assert body["messages"][1]["content"] == "tree on the line, it's dead"
    assert (out.fields["hazard"], out.severity, out.fields["energized"], out.source) == (
        "tree_on_line", "high", "no", "llm:Qwen/Qwen3-8B")


def test_an_unreachable_model_is_reported_not_fatal():
    with pytest.raises(ExtractorUnavailable, match="didn't answer"):
        asyncio.run(LlmExtractor("http://127.0.0.1:9/v1", "m", timeout_s=2).extract("pole down", VOCAB))


def test_two_ids_of_the_same_kind_go_to_the_one_said_first_in_every_process():
    """Candidates are a set: a tie used to go to whichever the hash seed put first (found by the T7.2 eval)."""
    import subprocess
    import sys

    code = ("from fieldvoice_api.pipeline.extract import RuleExtractor, Vocabulary;"
            "v = Vocabulary(id_formats={'transformer': 'T-\\\\d{4}'});"
            "print(RuleExtractor().run('Two transformers blown, T-5003 and T-5001.', v).fields['asset_id'])")
    seen = {subprocess.run([sys.executable, "-c", code], capture_output=True, text=True, check=True,
                           env={"PYTHONHASHSEED": str(seed)}).stdout.strip() for seed in range(6)}
    assert seen == {"T5003"}


# ---- the wider fields (Rscribe T7.27) --------------------------------------------------------------------

@pytest.mark.parametrize(("text", "road"), [
    ("tree across the road on county road nine", "blocked"),
    ("water over the road at the creek crossing, pole leaning", "flooded"),
    ("road is clear, pole leaning toward the ditch", "clear"),
    ("pole leaning toward the ditch", "unknown"),
])
def test_rules_hear_road_access(text, road):
    e = rules(text)
    assert e.fields["road_access"] == road
    assert ("road_access" in e.evidence) is (road != "unknown")


def test_rules_hear_equipment_an_earlier_report_and_photos_by_number():
    e = rules("same one as this morning on maple, we need a bucket truck and a chipper. "
              "the second photo shows the break and picture four the tree")
    f = e.fields
    assert f["equipment_needed"] == ["bucket truck", "chipper"]
    assert f["related_mentions"] == ["same one as"]
    assert f["photo_refs"] == [{"photo": 2, "about": ""}, {"photo": 4, "about": ""}]
    quiet = rules("pole leaning on maple").fields
    assert not {"equipment_needed", "related_mentions", "photo_refs"} & set(quiet)


def test_photos_are_named_in_every_way_a_scouter_says_them_and_once():
    assert photo_mentions("first photo, photo number two, picture 3, the third picture again") == [1, 2, 3]
    assert photo_mentions("we took photos of the pole") == []


def test_the_models_wider_fields_are_trimmed_and_unknowns_left_out():
    llm = LlmExtractor("http://127.0.0.1:9/v1", "m")
    f = llm.parse(json.dumps(answer(
        dispatcher_headline="  Wire down   on Maple ", notes_for_others="Dog in the yard at 12.",
        location_phrases=["Maple and 5th", "maple  and 5th"], location_confidence="approximate",
        road_access="blocked", crew_type_needed="line", equipment_needed=["bucket truck", "Bucket Truck"],
        related_mentions=["the one I called in"], photo_refs=[{"photo": 2, "about": "the break"},
                                                              {"photo": 2, "about": "again"}])), VOCAB).fields
    assert f["dispatcher_headline"] == "Wire down on Maple" and f["notes_for_others"] == "Dog in the yard at 12."
    assert f["location_phrases"] == ["Maple and 5th"] and f["equipment_needed"] == ["bucket truck"]
    assert (f["location_confidence"], f["road_access"], f["crew_type_needed"]) == ("approximate", "blocked", "line")
    assert f["photo_refs"] == [{"photo": 2, "about": "again"}]
    empty = llm.parse(json.dumps(answer(dispatcher_headline="   ")), VOCAB).fields
    assert not {"dispatcher_headline", "location_confidence", "road_access", "crew_type_needed", "photo_refs",
                "equipment_needed"} & set(empty)


@pytest.mark.parametrize("bad", [
    {"dispatcher_headline": "x" * 81}, {"notes_for_others": "x" * 201}, {"road_access": "muddy"},
    {"crew_type_needed": "astronaut"}, {"location_confidence": "certain"}, {"equipment_needed": [""]},
    {"equipment_needed": ["x"] * 9}, {"photo_refs": [{"photo": 0, "about": ""}]},
    {"photo_refs": [{"photo": 21, "about": ""}]}, {"photo_refs": [{"photo": 1}]},
    {"location_phrases": ["x" * 121]}])
def test_wider_fields_outside_the_schema_refuse_the_answer(bad):
    with pytest.raises(ExtractorUnavailable, match="doesn't fit the schema"):
        LlmExtractor("http://127.0.0.1:9/v1", "m").parse(json.dumps(answer(**bad)), VOCAB)


def test_places_ties_and_photos_the_scouter_never_said_are_dropped():
    text = "pole down at maple and fifth, same as the one i called in at pole one oh four three, see the second photo"
    ex = ground(Extraction({"location_phrases": ["maple and fifth", "elm street"],
                            "related_mentions": ["the one i called in", "report 1043", "report 7777", "the oak"],
                            "photo_refs": [{"photo": 2, "about": "pole"}, {"photo": 5, "about": "made up"}]},
                           "low", False, {}, "llm:m"), text, VOCAB)
    f = ex.fields
    assert f["location_phrases"] == ["maple and fifth"]
    assert f["related_mentions"] == ["the one i called in", "report 1043"]
    assert f["photo_refs"] == [{"photo": 2, "about": "pole"}]
    ids = ground(Extraction({"location_phrases": ["pole P-1043", "P-1043 on Maple Street"]}, "low", False, {},
                            "llm:m"), "wire down at pole P-1043 on Maple Street", VOCAB)
    assert ids.fields["location_phrases"] == ["P-1043 on Maple Street"]   # an id alone is the asset id, not a place
    road = ground(Extraction({"location_phrases": ["County Road 9", "County Road 8"]}, "low", False, {}, "llm:m"),
                  "tree down on county road nine", VOCAB)
    assert road.fields["location_phrases"] == ["County Road 9"]
    none = ground(Extraction({"location_phrases": ["elm"], "related_mentions": ["the oak"],
                              "photo_refs": [{"photo": 1, "about": ""}]}, "low", False, {}, "llm:m"), "pole down", VOCAB)
    assert not {"location_phrases", "related_mentions", "photo_refs"} & set(none.fields)


@pytest.mark.parametrize(("line", "kept"), [
    ("Tree on line at P-4410 on County Road 9, road blocked", True),
    ("Outage on Feeder 7, 40 customers out", True),
    ("Wire down at P-1043 on Oak", False),               # an id nobody said
    ("tell the crew the gate code is 4411", False),
])
def test_a_headline_or_note_with_a_number_never_said_is_dropped(line, kept):
    text = "tree across the road on county road nine at pole p four four one oh, forty customers out on feeder seven"
    f = ground(Extraction({"dispatcher_headline": line, "notes_for_others": line}, "low", False, {}, "llm:m"),
               text, VOCAB).fields
    assert ("dispatcher_headline" in f, "notes_for_others" in f) == (kept, kept)


def test_the_model_adds_to_the_rules_lists_and_its_unknown_road_keeps_theirs():
    base = rules("tree across the road, need a chipper, it's the one i reported, second photo shows it")
    model = Extraction({"road_access": "unknown", "equipment_needed": ["bucket truck", "Chipper"],
                        "related_mentions": ["report 12"], "photo_refs": [{"photo": 2, "about": "the tree"}],
                        "crew_type_needed": "tree"}, "low", False, {}, "llm:m")
    f = merge(base, model).fields
    assert f["road_access"] == "blocked" and f["crew_type_needed"] == "tree"
    assert f["equipment_needed"] == ["bucket truck", "Chipper"]
    assert f["related_mentions"] == ["report 12", "the one i reported"]
    assert f["photo_refs"] == [{"photo": 2, "about": "the tree"}]
    clear = merge(base, Extraction({"road_access": "clear"}, "low", False, {}, "llm:m")).fields
    assert clear["road_access"] == "clear"   # a said road is the model's call to make


def test_the_review_bundle_shows_the_crew_what_they_will_be_told():
    from fieldvoice_api.pipeline.jobs import build_bundle
    from jsonschema import Draft202012Validator as V
    from referencing import Registry, Resource

    from .conftest import SCHEMAS

    text = "tree across the road on maple, need a bucket truck"
    ex = merge(rules(text), Extraction({"crew_type_needed": "tree", "notes_for_others": "Dog in the yard.",
                                        "dispatcher_headline": "Tree on line, Maple, road blocked"},
                                       "low", False, {}, "llm:m"))
    transcript = {"segments": [{"text": text, "start_ms": 0, "end_ms": 4000}]}
    b = build_bundle({"id": "s1", "urgent_hint": False}, transcript, ex, [], None, {}, VOCAB)
    slots = {s["key"]: s for s in b["reports"][0]["slots"]}
    assert slots["road_access"]["display"] == "blocked" and slots["road_access"]["evidence"]["text"] == "across the road"
    assert slots["crew_type_needed"]["display"] == "tree"
    assert slots["equipment_needed"]["display"] == "bucket truck"
    assert slots["notes_for_others"]["display"] == "Dog in the yard."
    schema = json.loads((SCHEMAS / "review-bundle.schema.json").read_text())
    V({"$ref": f"{schema['$id']}#/$defs/fields"},
      registry=Registry().with_resource(schema["$id"], Resource.from_contents(schema))).validate(b["reports"][0]["fields"])
    quiet = build_bundle({"id": "s1", "urgent_hint": False}, {"segments": [{"text": "pole leaning", "start_ms": 0,
                                                                            "end_ms": 900}]},
                         rules("pole leaning"), [], None, {}, VOCAB)
    assert not {"road_access", "crew_type_needed", "equipment_needed", "notes_for_others"} & {
        s["key"] for s in quiet["reports"][0]["slots"]}
