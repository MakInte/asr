"""The checks on the digest's AI wording (digestdraft.py): what a sentence may say. No database, no model."""

import pytest

from fieldvoice_api.digestdraft import SENTENCES, check, complete, facts, schema, wrong
from fieldvoice_api.pipeline.schema_subset import problems

LINES = [{"key": "open.total", "section": "open", "text": "7 faults are open: 2 critical, 5 high."},
         {"key": "crews.working", "section": "crews", "text": "3 crews are on 4 open work orders."},
         {"key": "attention.crew_silent", "section": "attention",
          "text": "1 work order has had no crew update for over 2 h (Crew 6); the longest for 2 h 50 min."}]
OPEN, CREWS, SILENT = (ln["text"] for ln in LINES)
FILED = "23 faults were filed in the last 12 h: 3 critical, 20 high."


@pytest.mark.parametrize("text, cited", [
    ("7 faults are open, 2 critical and 5 high.", [OPEN]),
    ("Seven faults are open: two critical, five high.", [OPEN]),
    ("3 crews are on 4 work orders, and 7 faults are open.", [OPEN, CREWS]),
    ("Crew 6 has sent no update for 2 h 50 min. One work order is affected.", [SILENT]),
    ("Twenty-three faults were filed in the last 12 h: three critical, twenty high.", [FILED]),
])
def test_a_sentence_that_says_what_its_lines_say(text, cited):
    assert wrong(text, cited) is None


@pytest.mark.parametrize("text, cited, why", [
    ("8 faults are open.", [OPEN], "number 8"),
    ("Eight faults are open.", [OPEN], "number 8"),
    ("7 faults are open: 5 critical, 2 high.", [OPEN], "figure"),
    ("4 crews are on 3 open work orders.", [CREWS], "figure"),
    ("3 crews are on 4 open work orders.", [OPEN], "number"),          # true, but not of the line it cites
    ("7 faults are open, most of them high.", [OPEN], "claim most"),
    ("7 faults are open; crews should start with the 2 critical.", [OPEN], "claim should"),
    ("1 work order has had no update from Harbor East for 2 h 50 min.", [SILENT], "name Harbor"),
    ("Twenty-four faults were filed in the last 12 h.", [FILED], "number 24"),
    ("3 crews are on 4 open work orders, and 23 faults were filed, in the last 12 h.", [CREWS, FILED], "window"),
    ("1 work order has had no crew update for 50 min.", [SILENT], "figure 50 min"),
])
def test_a_sentence_that_does_not(text, cited, why):
    got = wrong(text, cited)
    assert got and got.startswith(why)


def test_check_keeps_what_holds_and_names_its_lines():
    good, dropped = check({"sentences": [{"facts": [1, 1], "text": " 7  faults are open. "}, {"facts": [2], "text": "9 crews are out."}]}, LINES)
    assert good == [{"text": "7 faults are open.", "lines": ["open.total"]}]
    assert dropped == ["number 9: 9 crews are out."]


def test_an_attention_line_without_a_sentence_is_added_in_the_rules_own_words():
    good = [{"text": "7 faults are open.", "lines": ["open.total"]}]
    assert complete(good, LINES) == good + [{"text": SILENT, "lines": ["attention.crew_silent"]}]
    said = [{"text": "Crew 6 is quiet.", "lines": ["attention.crew_silent"]}]
    assert complete(said, LINES) == said
    assert complete([], LINES) == []      # nothing held: that is a failed draft, not a copy of the rules


@pytest.mark.parametrize("answer", [None, {}, {"sentences": []}, {"sentences": [{"facts": [4], "text": "x"}]},
                                    {"sentences": [{"facts": [1], "text": "x"}] * (SENTENCES + 1)}])
def test_an_answer_outside_the_schema_gives_nothing(answer):
    good, dropped = check(answer, LINES)
    assert good == [] and dropped[0].startswith("schema")


def test_the_schema_is_one_llama_cpp_enforces():
    assert problems(schema(12)) == []
    assert facts(LINES).splitlines()[0] == "1. [open] 7 faults are open: 2 critical, 5 high."
