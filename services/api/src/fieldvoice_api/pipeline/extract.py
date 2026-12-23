"""From transcript to report fields (plan 2.2, SRV-EXT-1). Two extractors, one shape (`Extraction`):

* `RuleExtractor`: deterministic, from the org's own lists (hazard types with their spoken names, materials,
  circuits, asset id formats). Always runs: it is the floor the model can't go under.
* `LlmExtractor`: Qwen3-8B (or any model) on a local llama.cpp server (or vLLM), constrained to
  `fields_schema` (JSON-schema guided decoding) and checked against it again here. The URL must be on the appliance's own network; the egress check (tools/check-egress.py)
  fails on any outside host in config. It never sees the register or anyone's position, only the words.

`merge(rules, model)`: the model fills and refines fields, but may raise severity and never lower it, and
can't clear a safety hazard the rules found. A safety hazard is urgent and doesn't wait for review: the
worker still reviews the report, but the fault is filed and announced at once (plan 2.2, jobs.py).

Whatever comes out is then checked by the verifier (verify.py) against the words and the register.
"""

from __future__ import annotations

import asyncio
import json
import re
import urllib.error
import urllib.request
from dataclasses import dataclass, field
from typing import Any, Protocol

from .numbers import id_candidates, matches_format, normalize_id, numbers
from .schema_subset import validate

SEVERITY_RANK = {"info": 0, "low": 1, "medium": 2, "high": 3, "critical": 4}
SEVERITIES = list(SEVERITY_RANK)


@dataclass(frozen=True)
class HazardType:
    code: str
    name: str
    spoken: tuple[str, ...]
    severity: str = "medium"
    safety: bool = False


@dataclass(frozen=True)
class Material:
    code: str
    name: str
    unit: str
    spoken: tuple[str, ...] = ()


@dataclass(frozen=True)
class Circuit:
    code: str
    name: str
    aliases: tuple[str, ...] = ()


#: Used when an org has set up no hazard types of its own (setup tool, plan 1.6).
DEFAULT_HAZARDS = (
    HazardType("wire_down", "Wire down", ("wire down", "wires down", "line down", "lines down", "downed wire",
                                          "conductor down", "conductor on the ground"), "critical", True),
    HazardType("arcing", "Arcing or sparking", ("arcing", "sparking", "sparks"), "critical", True),
    HazardType("fire", "Fire", ("fire", "smoke", "burning", "on fire"), "critical", True),
    HazardType("pole_down", "Pole down", ("pole down", "broken pole", "snapped pole", "pole is down"), "high", True),
    HazardType("tree_on_line", "Tree on line", ("tree on the line", "tree on line", "tree on the wire",
                                                "limb on the line", "branch on the line", "tree in the lines"), "high"),
    HazardType("leaning_pole", "Leaning pole", ("leaning", "pole leaning", "leaning pole"), "medium"),
    HazardType("transformer_damage", "Transformer damage", ("transformer leaking", "blown transformer",
                                                            "oil leak", "transformer blew"), "medium"),
    HazardType("outage", "Outage", ("customers out", "no power", "outage", "power is out"), "medium"),
)

ASSET_TYPES = {  # spoken → register asset_type (dataimport type_map targets)
    "pole": "pole", "transformer": "transformer", "xfmr": "transformer", "span": "span", "switch": "switch",
    "fuse": "fuse", "cutout": "fuse", "recloser": "recloser", "regulator": "regulator", "capacitor": "capacitor",
    "meter": "meter", "streetlight": "streetlight", "street light": "streetlight", "substation": "substation",
    "circuit": "circuit", "feeder": "circuit",
}
SAFETY_WORDS = ("wire down", "line down", "arcing", "sparking", "fire", "smoke", "energized on the ground",
                "hot wire", "live wire", "people nearby", "public nearby")
#: Wider fields (Rscribe T7.27): the dashboard and the jobs read them; the model fills them, the rules some.
ROAD_ACCESS = ["clear", "blocked", "flooded", "unknown"]
CREW_TYPES = ["line", "tree", "pole", "transformer", "substation", "underground", "service", "none", "unknown"]
LOCATION_CONFIDENCE = ["exact", "approximate", "vague", "none"]
HEADLINE_MAX, NOTES_MAX = 80, 200
#: (phrase, road_access), the first said wins: "the road is blocked", "water over the road".
ROAD_WORDS = (("road is clear", "clear"), ("road's clear", "clear"), ("road is open", "clear"),
              ("passable", "clear"), ("flooded", "flooded"), ("under water", "flooded"),
              ("water over the road", "flooded"), ("water across the road", "flooded"),
              ("road is blocked", "blocked"), ("road's blocked", "blocked"), ("blocking the road", "blocked"),
              ("road blocked", "blocked"), ("road is closed", "blocked"), ("road closed", "blocked"),
              ("across the road", "blocked"), ("impassable", "blocked"), ("can't get through", "blocked"),
              ("cannot get through", "blocked"))
EQUIPMENT_WORDS = ("bucket truck", "digger derrick", "chipper", "crane", "line truck", "pole trailer",
                   "boom truck", "excavator", "generator", "track machine", "aerial lift")
EARLIER_WORDS = ("reported earlier", "called in earlier", "the one i called in", "the one i reported",
                 "same as before", "same one as", "like the last one", "earlier report")
ORDINALS = {"first": 1, "second": 2, "third": 3, "fourth": 4, "fifth": 5, "sixth": 6, "seventh": 7,
            "eighth": 8, "ninth": 9, "tenth": 10, "last": None}
_PHOTO_RX = re.compile(r"\b(?:(first|second|third|fourth|fifth|sixth|seventh|eighth|ninth|tenth)\s+"
                       r"(?:photo|picture|pic|shot|image)|(?:photo|picture|pic|shot|image)\s+(?:number\s+)?"
                       r"(one|two|three|four|five|six|seven|eight|nine|ten|\d{1,2}))\b")
ENERGIZED = (("de-energized", "no"), ("de energized", "no"), ("deenergized", "no"), ("isolated", "no"),
             ("grounded", "no"), ("still energized", "yes"), ("energized", "yes"), ("live wire", "yes"),
             ("hot wire", "yes"))


@dataclass
class Vocabulary:
    hazards: tuple[HazardType, ...] = DEFAULT_HAZARDS
    materials: tuple[Material, ...] = ()
    circuits: tuple[Circuit, ...] = ()
    id_formats: dict[str, str] = field(default_factory=dict)

    def phrases(self) -> list[str]:
        """What speech recognition should listen for (stt.py phrase boosting)."""
        out = [p for h in self.hazards for p in (h.name, *h.spoken)]
        out += [p for m in self.materials for p in (m.name, *m.spoken)]
        out += [p for c in self.circuits for p in (c.name, *c.aliases)]
        return out + sorted(set(ASSET_TYPES))


@dataclass
class Extraction:
    fields: dict[str, Any]
    severity: str
    safety: bool
    evidence: dict[str, str] = field(default_factory=dict)   # field → the words it came from
    source: str = "rules"


class Extractor(Protocol):
    name: str

    async def extract(self, text: str, vocab: Vocabulary) -> Extraction: ...


def _phrase_rx(p: str) -> re.Pattern:
    return re.compile(r"\b" + r"[\s-]+".join(map(re.escape, p.lower().split())) + r"\b")


def _find(text: str, phrases) -> tuple[str, int] | None:
    """The earliest phrase in the text, longest first at the same place: (matched text, position)."""
    best = None
    for p in phrases:
        m = _phrase_rx(p).search(text)
        if m and (best is None or m.start() < best[1] or (m.start() == best[1] and len(m.group(0)) > len(best[0]))):
            best = (m.group(0), m.start())
    return best


_NUM_WORDS = r"(?:\d[\d,.]*|zero|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|" \
             r"fifteen|sixteen|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety|" \
             r"hundred|thousand|a|an|and|half)"


_DIGIT_WORDS = r"(?:zero|oh|o|one|two|three|four|five|six|seven|eight|nine|ten|twenty|thirty|forty|fifty|sixty|" \
               r"seventy|eighty|ninety|hundred|thousand|\d+)"
_ID_WORDS = re.compile(r"\s*(?:number\s+)?((?:[a-z]\b[\s-]*){0,3}[a-z]{0,4}-?(?:\b" + _DIGIT_WORDS + r"\b[\s-]*)+)")


def _quantity_before(text: str, pos: int) -> tuple[float, str] | None:
    """The number said right before `pos` ("two crossarms", "a hundred twenty customers")."""
    m = re.search(r"((?:\b" + _NUM_WORDS + r"\b[\s-]*)+)$", text[:pos])
    if not m:
        return None
    words = re.sub(r"^(?:and|a|an)\s+(?=\S)", "", m.group(1).strip()) if len(m.group(1).split()) > 1 else m.group(1).strip()
    nums = numbers(words)
    if nums:
        return nums[-1] if len(nums) > 1 else nums[0], words
    if re.fullmatch(r"(a|an)", words):
        return 1, words
    return None


def _said_at(text: str, normalized_id: str) -> int:
    """Where a written id first appears in the text, separators ignored ("p-1043" for P1043); spoken ids, which
    don't appear letter for letter, count as said last."""
    rx = r"[^a-z0-9]*".join(map(re.escape, normalized_id.lower()))
    m = re.search(rx, text.lower())
    return m.start() if m else len(text)


class RuleExtractor:
    name = "rules"

    async def extract(self, text: str, vocab: Vocabulary) -> Extraction:
        return self.run(text, vocab)

    def run(self, text: str, vocab: Vocabulary) -> Extraction:
        t = " ".join(text.lower().split())
        fields: dict[str, Any] = {}
        ev: dict[str, str] = {}
        severity, safety = "low", False

        hits = [(h, f) for h in vocab.hazards if (f := _find(t, (h.name, *h.spoken)))]
        if hits:
            # The gravest hazard named is the report's; ties go to the one said first.
            h, (said, _) = max(hits, key=lambda x: (SEVERITY_RANK[x[0].severity], x[0].safety, -x[1][1]))
            fields["hazard"] = h.code
            ev["hazard"] = said
            severity, safety = h.severity, h.safety
        if (w := _find(t, SAFETY_WORDS)) is not None:
            safety = True
            ev.setdefault("safety", w[0])
            if SEVERITY_RANK[severity] < SEVERITY_RANK["high"]:
                severity = "high"

        # Equipment before the circuit it's on ("circuit 11 at pole P-1002" is about the pole).
        mentions = sorted(((m.start(), m.group(0)) for k in ASSET_TYPES for m in _phrase_rx(k).finditer(t)),
                          key=lambda x: (ASSET_TYPES[re.sub(r"[\s-]+", " ", x[1])] == "circuit", x[0]))
        if mentions:
            pos, said = mentions[0]
            fields["asset_type"] = ASSET_TYPES[re.sub(r"[\s-]+", " ", said)]
            ev["asset_type"] = said
            after = t[pos + len(said):][:60]
            ids = [c for c in id_candidates(after) if len(c) >= 3]
            fmt = vocab.id_formats.get(fields["asset_type"])
            if ids:
                # One in the org's format beats a letter-prefixed id, which beats a bare number; then the longest;
                # then the one said first ("T-5001 and T-5003"). `ids` is a set: without the last two keys a tie
                # went to whichever the process's hash seed put first (found by the T7.2 eval set).
                def rank(c):
                    return (bool(fmt and matches_format(fmt, c)), not c.isdigit(), len(c), -_said_at(after, c), c)
                fields["asset_id"] = max(ids, key=rank)
                said_id = _ID_WORDS.match(after)
                ev["asset_id"] = (said_id.group(1) if said_id else after).strip()[:40]
        written = re.search(r"\b[A-Za-z]{1,4}-\d{2,}\b", text)
        if written and "asset_id" not in fields:
            fields["asset_id"] = normalize_id(written.group(0))
            ev["asset_id"] = written.group(0)

        if (c := _find(t, [p for c in vocab.circuits for p in (c.name, *c.aliases)])) is not None:
            for circ in vocab.circuits:
                if _find(c[0], (circ.name, *circ.aliases)):
                    fields["circuit"] = circ.code
                    ev["circuit"] = c[0]
                    break

        for phrase, value in ENERGIZED:
            if _phrase_rx(phrase).search(t):
                fields["energized"] = value
                ev["energized"] = phrase
                break
        else:
            fields["energized"] = "unknown"

        if (m := re.search(r"customers?\s+(?:are\s+)?out", t)) is not None:
            q = _quantity_before(t, m.start())
            if q:
                fields["customers_out"] = int(q[0])
                ev["customers_out"] = f"{q[1]} {m.group(0)}"

        found = []   # (position, material, quantity): materials in the order they were said
        for mat in vocab.materials:
            for p in (mat.name, *mat.spoken):
                if (m := _phrase_rx(p).search(t)) is not None:
                    found.append((m.start(), mat, m.group(0), _quantity_before(t, m.start())))
                    break
        mats = []
        for _, mat, said, q in sorted(found, key=lambda x: x[0]):
            # No quantity said: none is filled in (the verifier would rightly flag a guessed one).
            mats.append({"code": mat.code, "name": mat.name, "unit": mat.unit} | ({"quantity": q[0]} if q else {}))
            ev[f"materials/{len(mats) - 1}"] = f"{q[1]} {said}" if q else said
        if mats:
            fields["materials"] = mats
        fields["safety_hazard"] = safety
        fields["summary"] = summary(text)
        wider(t, fields, ev)
        return Extraction(fields, severity, safety, ev, "rules")


def wider(t: str, fields: dict[str, Any], ev: dict[str, str]) -> None:
    """The wider fields the words alone settle (T7.27), from the lower-cased text: road access, equipment
    asked for, a tie to an earlier report, photos named by number. The model fills the rest."""
    if (r := _find(t, [p for p, _ in ROAD_WORDS])) is not None:
        fields["road_access"] = next(v for p, v in ROAD_WORDS if _phrase_rx(p).fullmatch(r[0]))
        ev["road_access"] = r[0]
    else:
        fields["road_access"] = "unknown"
    gear = sorted(((m.start(), m.group(0)) for w in EQUIPMENT_WORDS for m in [_phrase_rx(w).search(t)] if m))
    if gear:
        fields["equipment_needed"] = [g for _, g in gear]
    if (e := _find(t, EARLIER_WORDS)) is not None:
        fields["related_mentions"] = [e[0]]
    refs = photo_mentions(t)
    if refs:
        fields["photo_refs"] = [{"photo": n, "about": ""} for n in refs]


def photo_mentions(text: str) -> list[int]:
    """Photos named by number, in order: "the second photo", "picture 3", "photo number two"."""
    out = []
    for m in _PHOTO_RX.finditer(text.lower()):
        word = m.group(1) or m.group(2)
        n = ORDINALS.get(word) or _UNIT_SAID.get(word) or (int(word) if word.isdigit() else None)
        if n and n not in out:
            out.append(n)
    return out


def summary(text: str, limit: int = 160) -> str:
    s = " ".join(text.split())
    if len(s) <= limit:
        return s
    cut = s.rfind(" ", 0, limit)
    return s[: cut if cut > 0 else limit] + "…"


async def load_vocabulary(conn, org_id) -> Vocabulary:
    """The org's lists from the setup tool (plan 1.6); the built-in hazard types if it has none."""
    rows = await (await conn.execute(
        "SELECT list, code, name, attrs FROM app.code_list_item WHERE org_id = %s AND active ORDER BY list, sort, code",
        (org_id,))).fetchall()
    hazards = tuple(HazardType(r["code"], r["name"], tuple(a.strip() for a in (r["attrs"].get("spoken") or "").split(",")
                                                           if a.strip()),
                               r["attrs"].get("severity", "medium"), r["attrs"].get("safety") == "yes")
                    for r in rows if r["list"] == "hazard_type")
    circuits = tuple(Circuit(r["code"], r["name"], tuple(r["attrs"].get("aliases") or ()))
                     for r in rows if r["list"] == "circuit")
    formats = {r["code"]: r["attrs"]["pattern"] for r in rows if r["list"] == "asset_id_format"}
    mats = await (await conn.execute(
        "SELECT code, name, unit FROM app.material_item WHERE org_id = %s AND active ORDER BY code", (org_id,))).fetchall()
    materials = tuple(Material(m["code"], m["name"], m["unit"], _material_names(m["name"])) for m in mats)
    return Vocabulary(hazards or DEFAULT_HAZARDS, materials, circuits, formats)


def _material_names(name: str) -> tuple[str, ...]:
    """How a crew says a catalogue name: "Crossarm, 8 ft fiberglass" is "crossarm(s)" / "cross arm(s)"."""
    head = re.split(r"[,(;/]| - ", name)[0].strip().lower()
    head = re.sub(r"\b\d+(\.\d+)?\s*(ft|in|kva|kv|a|amp|mm)\b", "", head).strip()
    if not head:
        return ()
    out = {head, head + "s" if not head.endswith("s") else head}
    for a, b in (("crossarm", "cross arm"), ("cutout", "cut out")):
        out |= {x.replace(a, b) for x in out}
    return tuple(sorted(out))


# ---- the model ---------------------------------------------------------------------------------


#: An id written down: a short letter prefix, then digits ("P-1043", "T 2210", "1047"). Anchored, as llama.cpp
#: needs (schema_subset.py). Requiring a digit keeps the model from copying words ("NORTH", "ONEOHFOUR") into
#: the id, which the T7.3 eval run caught.
ASSET_ID_PATTERN = r"^[A-Za-z]{0,4}[ -]?[0-9][0-9 -]{0,19}$"


WIDE = ("dispatcher_headline", "location_phrases", "location_confidence", "road_access", "crew_type_needed",
        "equipment_needed", "related_mentions", "notes_for_others", "photo_refs")


def fields_schema(vocab: Vocabulary) -> dict[str, Any]:
    """What the model may answer: closed, with the org's own codes as enums, in the subset every runtime
    enforces (schema_subset.py: llama.cpp drops the rest without saying so). Every field is required, null
    when not said, so the grammar never lets the model skip one or make up another."""
    hazards = [h.code for h in vocab.hazards] or ["other"]
    mats = [m.code for m in vocab.materials]
    material = {"type": "object", "additionalProperties": False, "required": ["code", "quantity"],
                "properties": {"code": {"enum": mats}, "quantity": {"type": "integer", "minimum": 1, "maximum": 100000}}}
    return {
        "type": "object", "additionalProperties": False,
        "required": ["hazard", "severity", "safety_hazard", "asset_type", "asset_id", "circuit", "energized",
                     "customers_out", "materials", "summary", *WIDE],
        "properties": {
            "hazard": {"enum": [*hazards, None]},
            "severity": {"enum": SEVERITIES},
            "safety_hazard": {"type": "boolean"},
            "asset_type": {"enum": [*sorted(set(ASSET_TYPES.values())), None]},
            "asset_id": {"anyOf": [{"type": "string", "pattern": ASSET_ID_PATTERN}, {"type": "null"}]},
            "circuit": {"enum": [*[c.code for c in vocab.circuits], None]},
            "energized": {"enum": ["yes", "no", "unknown"]},
            "customers_out": {"anyOf": [{"type": "integer", "minimum": 0, "maximum": 10000000}, {"type": "null"}]},
            # No catalogue: no materials to name (an unknown code would be dropped anyway).
            "materials": {"type": "array", "maxItems": 20, "items": material} if mats else {"type": "array", "maxItems": 0},
            "summary": {"type": "string", "maxLength": 300},
            "dispatcher_headline": {"type": ["string", "null"], "maxLength": HEADLINE_MAX},
            "location_phrases": {"type": "array", "maxItems": 5, "items": {"type": "string", "maxLength": 120}},
            "location_confidence": {"enum": LOCATION_CONFIDENCE},
            "road_access": {"enum": ROAD_ACCESS},
            "crew_type_needed": {"enum": CREW_TYPES},
            "equipment_needed": {"type": "array", "maxItems": 8,
                                 "items": {"type": "string", "minLength": 1, "maxLength": 60}},
            "related_mentions": {"type": "array", "maxItems": 5,
                                 "items": {"type": "string", "minLength": 1, "maxLength": 60}},
            "notes_for_others": {"type": ["string", "null"], "maxLength": NOTES_MAX},
            "photo_refs": {"type": "array", "maxItems": 5, "items": {
                "type": "object", "additionalProperties": False, "required": ["photo", "about"],
                "properties": {"photo": {"type": "integer", "minimum": 1, "maximum": 20},
                               "about": {"type": "string", "maxLength": 80}}}},
        },
    }


PROMPT = """You turn a utility scouter's spoken field report into fields. Use only what the scouter said.
- hazard: the hazard the scouter reports, from the list below, or null. A hazard the scouter takes back
  ("scratch that", "not ours") or says is absent ("no outage") is not reported.
- severity: the hazard's usual severity (in the list); higher only if the scouter's words make it worse.
  With no hazard, low unless the words say otherwise.
- safety_hazard: true only for a danger to people now (a live wire down, fire, arcing, a pole falling).
- asset_type and asset_id: the equipment the report is about and its id, written with digits ("pole p one oh
  four three" is P-1043, "t twenty two ten" is T-2210): the corrected one after a correction, the first one
  when two are said. null when no id is said. Never make up an id. A feeder or circuit number is the circuit,
  not an asset_id; an address or a count of customers is not an asset_id.
- circuit: from the list, only if the scouter says that circuit's name or number; otherwise null.
- energized: "yes" or "no" only if the scouter says the line is live or dead; otherwise "unknown".
- An outage is customers without power; a streetlight out is not one.
- customers_out: a number of customers or homes without power, only if the scouter says one; otherwise null.
- materials: only parts the scouter says are needed, with the number said; [] when none are asked for.
- summary: one short sentence.
- dispatcher_headline: at most 80 characters for the dispatcher's live feed: what is wrong and where. Add
  asset_id only when it isn't null, and the circuit only when it isn't null; nothing else the scouter
  didn't say (no "unknown", no road state unless one was said).
- location_phrases: the scouter's own words for a place, copied as said: a street or road, an intersection,
  an address, a landmark, a distance from a landmark or a pole. Not an id on its own, and not where the
  damage lies on the spot (across a road, on a roof, over driveways). [] when none.
- location_confidence: exact (an address, an intersection or an asset id), approximate (a street, or near a
  landmark), vague ("somewhere on the north side"), none (nothing said about where).
- road_access: blocked if the road is blocked, closed or something lies across it; flooded if water covers
  it; clear only if the scouter says it is passable; otherwise unknown.
- crew_type_needed: line (wires, conductors, cutouts, fuses), tree (trees or limbs, no wire down), pole
  (a pole to set or replace), transformer, substation, underground (padmounts, underground cable), service (one
  customer's drop or meter), none (nothing to repair), unknown.
- equipment_needed: vehicles or tools the scouter says are needed ("bucket truck", "chipper"); [] when none.
- related_mentions: other assets, circuits or earlier reports the scouter ties this one to ("the one I
  called in earlier", "same as T-5007"), as said; [] when none.
- notes_for_others: a message the scouter asks to pass on to the crew or others (a gate, a dog, a customer
  to call), in the scouter's words, at most 200 characters; null when there is none.
- photo_refs: photos the scouter names by number ("in the second photo you can see the crossarm"): the
  number and what it shows; [] when none.
Hazard types: {hazards}
Materials: {materials}
Circuits: {circuits}
Answer with JSON only."""


class LlmExtractor:
    """A local OpenAI-compatible chat endpoint (llama.cpp's llama-server, vLLM, Ollama) with JSON-schema
    guided output. The answer is checked against the schema here as well: a runtime that can't enforce
    part of a schema drops it silently (schema_subset.py)."""

    def __init__(self, url: str, model: str, timeout_s: float = 60.0) -> None:
        self.url = url.rstrip("/") + "/chat/completions"
        self.model, self.timeout_s = model, timeout_s
        self.name = f"llm:{model}"

    async def extract(self, text: str, vocab: Vocabulary) -> Extraction:
        raw = await asyncio.to_thread(self._call, text, vocab)
        return ground(self.parse(raw, vocab), text, vocab)

    def _call(self, text: str, vocab: Vocabulary) -> str:
        system = PROMPT.format(
            hazards="; ".join(f"{h.code} ({h.name}, usually {h.severity})" for h in vocab.hazards) or "none",
            materials="; ".join(f"{m.code} ({m.name}, {m.unit})" for m in vocab.materials) or "none",
            circuits="; ".join(f"{c.code} ({c.name})" for c in vocab.circuits) or "none")
        body = {"model": self.model, "temperature": 0, "max_tokens": 1000,
                "messages": [{"role": "system", "content": system}, {"role": "user", "content": text}],
                "response_format": {"type": "json_schema",
                                    "json_schema": {"name": "report_fields", "schema": fields_schema(vocab)}},
                "chat_template_kwargs": {"enable_thinking": False}}
        req = urllib.request.Request(self.url, data=json.dumps(body).encode(), method="POST",
                                     headers={"Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=self.timeout_s) as r:  # noqa: S310 (local URL only)
                return json.load(r)["choices"][0]["message"]["content"]
        except (urllib.error.URLError, TimeoutError, KeyError, IndexError, ValueError) as e:
            raise ExtractorUnavailable(f"the extraction model didn't answer: {e}") from e

    def parse(self, raw: str, vocab: Vocabulary) -> Extraction:
        try:
            out = json.loads(raw)
        except ValueError as e:
            raise ExtractorUnavailable(f"the extraction model answered something that isn't JSON: {e}") from e
        if not isinstance(out, dict):
            raise ExtractorUnavailable("the extraction model's answer is not an object")
        if wrong := validate(fields_schema(vocab), out):
            raise ExtractorUnavailable(f"the extraction model's answer doesn't fit the schema: {'; '.join(wrong[:5])}")
        known_h = {h.code for h in vocab.hazards}
        known_m = {m.code: m for m in vocab.materials}
        f: dict[str, Any] = {}
        if out.get("hazard") in known_h:
            f["hazard"] = out["hazard"]
        if out.get("asset_type") in ASSET_TYPES.values():
            f["asset_type"] = out["asset_type"]
        if isinstance(out.get("asset_id"), str) and out["asset_id"].strip():
            f["asset_id"] = normalize_id(out["asset_id"])
        if out.get("circuit") in {c.code for c in vocab.circuits}:
            f["circuit"] = out["circuit"]
        f["energized"] = out.get("energized") if out.get("energized") in ("yes", "no", "unknown") else "unknown"
        if isinstance(out.get("customers_out"), int) and not isinstance(out["customers_out"], bool):
            f["customers_out"] = out["customers_out"]
        mats = []
        for m in out.get("materials") or []:
            if isinstance(m, dict) and m.get("code") in known_m and isinstance(m.get("quantity"), (int, float)):
                item = known_m[m["code"]]
                mats.append({"code": item.code, "name": item.name, "quantity": m["quantity"], "unit": item.unit})
        if mats:
            f["materials"] = mats
        safety = out.get("safety_hazard") is True
        f["safety_hazard"] = safety
        if isinstance(out.get("summary"), str) and out["summary"].strip():
            f["summary"] = summary(out["summary"], 300)
        f.update(_wide(out))
        severity = out.get("severity") if out.get("severity") in SEVERITY_RANK else "low"
        # Never below the org's own rule for the hazard the model itself named: the T7.3 eval run had Qwen3-8B
        # call a wire down "high" where the org says critical. Raising is the model's call, lowering isn't.
        if (h := next((h for h in vocab.hazards if h.code == f.get("hazard")), None)) is not None:
            severity = max(severity, h.severity, key=SEVERITY_RANK.__getitem__)
        return Extraction(f, severity, safety, {}, self.name)


def _wide(out: dict[str, Any]) -> dict[str, Any]:
    """The wider fields of a schema-valid answer, trimmed; unknown and empty ones left out."""
    f: dict[str, Any] = {}

    def text(v: Any, limit: int) -> str | None:
        return " ".join(v.split())[:limit] or None if isinstance(v, str) else None

    def texts(v: Any, limit: int) -> list[str]:
        seen: list[str] = []
        for x in v or []:
            if (t := text(x, limit)) and t.lower() not in {s.lower() for s in seen}:
                seen.append(t)
        return seen

    if h := text(out.get("dispatcher_headline"), HEADLINE_MAX):
        f["dispatcher_headline"] = h
    if n := text(out.get("notes_for_others"), NOTES_MAX):
        f["notes_for_others"] = n
    for k, limit in (("location_phrases", 120), ("equipment_needed", 60), ("related_mentions", 60)):
        if xs := texts(out.get(k), limit):
            f[k] = xs
    # "unknown", and a location "none", say nothing: left out, as an unsaid field is.
    for k, allowed, nothing in (("location_confidence", LOCATION_CONFIDENCE, "none"),
                                ("road_access", ROAD_ACCESS, "unknown"), ("crew_type_needed", CREW_TYPES, "unknown")):
        if out.get(k) in allowed and out[k] != nothing:
            f[k] = out[k]
    refs = [{"photo": r["photo"], "about": text(r.get("about"), 80) or ""} for r in out.get("photo_refs") or []
            if isinstance(r, dict) and isinstance(r.get("photo"), int) and not isinstance(r["photo"], bool)]
    if refs:
        f["photo_refs"] = list({r["photo"]: r for r in refs}.values())
    return f


def _said(phrase: str, text: str) -> bool:
    """Whether the phrase is in the words, case and spacing aside; or every word of it is, a number written
    in digits counting when the words spell it ("County Road 9" from "county road nine")."""
    norm = lambda x: " ".join(re.findall(r"[a-z0-9']+", x.lower()))  # noqa: E731
    if not norm(phrase):
        return False
    if norm(phrase) in norm(text):
        return True
    words = set(norm(text).split())
    return all(_could_be_said(text, w) if w.isdigit() else w in words for w in norm(phrase).split())


_GENERIC = {"feeder", "circuit", "line", "main", "the", "no", "number"}


def _could_be_said(text: str, digits: str) -> bool:
    """Whether the words could spell these digits: written ("1043"), digit by digit ("one oh four three"), or in
    pairs ("fifty one fifty", "sixty ten", "twenty three oh one")."""
    forms = []
    for tok in re.findall(r"[a-z]+|\d+", text.lower()):
        f = {tok} if tok.isdigit() else set()
        if tok in _DIGITS_SAID:
            f.add(_DIGITS_SAID[tok])
        if (n := _UNIT_SAID.get(tok)) is not None:
            f |= {str(n)} | ({str(n // 10)} if n >= 20 and n % 10 == 0 else set())
        forms.append(f)
    reach = {0}   # ends of prefixes of `digits` spelled by the run of words ending here
    for f in forms:
        reach = {0} | {k + len(x) for k in reach for x in f if digits.startswith(x, k)}
        if len(digits) in reach:
            return True
    return False


_DIGITS_SAID = {"oh": "0", "o": "0", "zero": "0"}
_UNIT_SAID = {w: i for i, w in enumerate("zero one two three four five six seven eight nine ten eleven twelve "
                                         "thirteen fourteen fifteen sixteen seventeen eighteen nineteen".split())}
_UNIT_SAID |= {w: 10 * i for i, w in enumerate("_ _ twenty thirty forty fifty sixty seventy eighty ninety".split())
               if w != "_"}


def _circuit_said(text: str, c: Circuit) -> bool:
    """Whether the words name the circuit at all: a word of its code, name or aliases beyond "feeder", "circuit"
    and the like, a number counting as said in words or digits ("circus seven" names Feeder 7)."""
    words = {w for p in (c.code, c.name, *c.aliases) for w in re.findall(r"[a-z]+|\d+", p.lower())} - _GENERIC
    words |= {w for w, n in _UNIT_SAID.items() if str(n) in words} | {str(n) for w, n in _UNIT_SAID.items() if w in words}
    said = set(re.findall(r"[a-z]+|\d+", text.lower()))
    return bool(words & said) or normalize_id(c.code).lower() in normalize_id(text).lower().split()


_ID_ONLY = re.compile(r"(?:(?:at|near|by|on)\s+)?(?:the\s+)?(?:(?:pole|poll|transformer|switch|regulator|meter|"
                      r"recloser|fuse|cutout)\s+)?(?:number\s+)?[a-z]{1,2}[\s-]?\d+", re.I)


def ground(ex: Extraction, text: str, vocab: Vocabulary) -> Extraction:
    """Drop an id or circuit the scouter never said, and an id that is a circuit's code. The schema keeps the model to the right shape and the org's
    codes, not to the words: the T7.3 eval run had Qwen3-8B fill "NORTH" in as the circuit of reports that name
    none. The rules' own id or circuit, if any, then stands (merge)."""
    f = dict(ex.fields)
    if "asset_id" in f and (not _could_be_said(text, re.sub(r"\D", "", f["asset_id"]))
                            or f["asset_id"] in {normalize_id(c.code) for c in vocab.circuits}):
        del f["asset_id"]   # a circuit's code is its circuit, not an asset id ("feeder twelve" isn't asset F12)
    circ = next((c for c in vocab.circuits if c.code == f.get("circuit")), None)
    if circ is not None and not _circuit_said(text, circ):
        del f["circuit"]
    # The scouter's own words, or nothing: a place, a tie to another report or a photo number never said
    # would send a crew or a link the wrong way.
    # An id alone ("pole P-4410") isn't a place: it is the asset id already (the T7.27 eval run gave many).
    if "location_phrases" in f and not (kept := [p for p in f["location_phrases"]
                                                 if _said(p, text) and not _ID_ONLY.fullmatch(p.strip())]):
        del f["location_phrases"]
    elif "location_phrases" in f:
        f["location_phrases"] = kept
    if "related_mentions" in f:
        kept = [m for m in f["related_mentions"]
                if _said(m, text) or ((d := re.sub(r"\D", "", m)) and _could_be_said(text, d))]
        if kept:
            f["related_mentions"] = kept
        else:
            del f["related_mentions"]
    # A number in the headline or the note the words can't spell is copied from somewhere else (the T7.27
    # eval had the prompt's own example id and gate code turn up in them): dropped, the feed's template stands.
    for k in ("dispatcher_headline", "notes_for_others"):
        if k in f and not all(_could_be_said(text, d) for d in re.findall(r"\d+", f[k])):
            del f[k]
    if "photo_refs" in f:
        said = set(photo_mentions(text))
        if kept := [r for r in f["photo_refs"] if r["photo"] in said]:
            f["photo_refs"] = kept
        else:
            del f["photo_refs"]
    return Extraction(f, ex.severity, ex.safety, ex.evidence, ex.source)


class ExtractorUnavailable(Exception):
    pass


def merge(rules: Extraction, model: Extraction | None) -> Extraction:
    """The model's fields over the rules', except: severity only goes up, a safety hazard stays one, a
    material or id the rules found isn't dropped because the model left it out, an "unknown" doesn't
    overwrite what the rules heard, and the rules' equipment, mentions and photos stay in the lists."""
    if model is None:
        return rules
    fields = dict(rules.fields)
    for k, v in model.fields.items():
        if v is not None and not (k in ("energized", "road_access") and v == "unknown"):
            fields[k] = v
    # Lists the rules found keep their items: the model adds, it doesn't drop (T7.27).
    for k in ("equipment_needed", "related_mentions"):
        if rules.fields.get(k) and model.fields.get(k):
            fields[k] = model.fields[k] + [x for x in rules.fields[k]
                                           if x.lower() not in {y.lower() for y in model.fields[k]}]
    if rules.fields.get("photo_refs") and model.fields.get("photo_refs"):
        have = {r["photo"] for r in model.fields["photo_refs"]}
        fields["photo_refs"] = model.fields["photo_refs"] + [r for r in rules.fields["photo_refs"]
                                                             if r["photo"] not in have]
    if "summary" in rules.fields and "summary" not in model.fields:
        fields["summary"] = rules.fields["summary"]
    severity = max(rules.severity, model.severity, key=SEVERITY_RANK.__getitem__)
    safety = rules.safety or model.safety
    fields["safety_hazard"] = safety
    return Extraction(fields, severity, safety, rules.evidence, f"{rules.source}+{model.source}")
