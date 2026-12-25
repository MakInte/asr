"""The JSON Schema subset a model may be held to, and a validator for it (Rscribe plan T7.3).

llama.cpp turns a `response_format` schema into a GBNF grammar and **silently drops** what it can't turn
into one (grammars/README.md in llama.cpp): the model then answers outside the schema and nothing says so.
So every schema sent to a model keeps to what llama.cpp, vLLM and Ollama all enforce:

* `type` (one, or a list such as `["string", "null"]`), `enum`, `const`;
* objects: `properties`, `required`, `additionalProperties: false`, no `patternProperties`;
* arrays: `items` (one schema), `minItems`/`maxItems`; no `prefixItems`, `contains`, `uniqueItems`;
* strings: `minLength`/`maxLength`, and `pattern` only anchored (`^...$`); no `format`;
* numbers: bounds (`minimum`, `maximum`) only on integers, and only integer bounds;
* `anyOf`/`oneOf` only on their own (never beside `properties`); no `$ref`, `not`, `if`/`then`/`else`, `allOf`.

`problems(schema)` lists what breaks that; tests/test_schema_subset.py runs it over every schema the
server sends to a model. `validate(schema, value)` checks an answer against a schema in the subset: the
server checks the model's whole answer itself and never trusts the grammar alone. Standard library only.
"""

from __future__ import annotations

import re
from typing import Any

ALLOWED = frozenset({"type", "enum", "const", "properties", "required", "additionalProperties", "items",
                     "minItems", "maxItems", "minLength", "maxLength", "pattern", "minimum", "maximum",
                     "anyOf", "oneOf", "description", "title"})
FORBIDDEN = {"prefixItems": "prefixItems", "patternProperties": "patternProperties", "$ref": "$ref",
             "$defs": "$defs", "definitions": "definitions", "format": "format", "uniqueItems": "uniqueItems",
             "contains": "contains", "not": "not", "if": "if/then/else", "then": "if/then/else",
             "else": "if/then/else", "allOf": "allOf", "exclusiveMinimum": "exclusive bounds",
             "exclusiveMaximum": "exclusive bounds", "multipleOf": "multipleOf", "dependentRequired": "dependencies",
             "dependentSchemas": "dependencies", "unevaluatedProperties": "unevaluatedProperties"}


def _types(s: dict) -> set[str]:
    t = s.get("type")
    return set(t) if isinstance(t, list) else {t} if t else set()


def problems(schema: Any, path: str = "$") -> list[str]:
    """What in `schema` llama.cpp would drop or misread; empty when it keeps to the subset."""
    if not isinstance(schema, dict):
        return [f"{path}: a schema must be an object"]
    out = []
    for k in schema:
        if k in FORBIDDEN:
            out.append(f"{path}: {FORBIDDEN[k]} is not in the subset")
        elif k not in ALLOWED:
            out.append(f"{path}: unknown keyword {k!r}")
    if ("anyOf" in schema or "oneOf" in schema) and "properties" in schema:
        out.append(f"{path}: properties beside anyOf/oneOf")
    if "properties" in schema and schema.get("additionalProperties") is not False:
        out.append(f"{path}: an object must say additionalProperties: false")
    if isinstance(schema.get("additionalProperties"), dict):
        out.append(f"{path}: additionalProperties must be false, not a schema")
    for bound in ("minimum", "maximum"):
        if bound in schema:
            if _types(schema) - {"integer", "null"}:
                out.append(f"{path}: {bound} on a non-integer type")
            if not isinstance(schema[bound], int) or isinstance(schema[bound], bool):
                out.append(f"{path}: {bound} must be an integer")
    if "pattern" in schema:
        p = schema["pattern"]
        if not (isinstance(p, str) and p.startswith("^") and p.endswith("$") and not p.endswith("\\$")):
            out.append(f"{path}: pattern {p!r} is not anchored with ^...$")
    if "items" in schema and not isinstance(schema["items"], dict):
        out.append(f"{path}: items must be one schema")
    for name, sub in (schema.get("properties") or {}).items():
        out += problems(sub, f"{path}.{name}")
    if isinstance(schema.get("items"), dict):
        out += problems(schema["items"], f"{path}[]")
    for key in ("anyOf", "oneOf"):
        for i, sub in enumerate(schema.get(key) or ()):
            out += problems(sub, f"{path}.{key}[{i}]")
    missing = set(schema.get("required") or ()) - set(schema.get("properties") or {})
    if missing:
        out.append(f"{path}: required names unknown properties {sorted(missing)}")
    return out


_PY = {"string": str, "boolean": bool, "object": dict, "array": list, "null": type(None)}


def _is(t: str, v: Any) -> bool:
    if t == "integer":
        return isinstance(v, int) and not isinstance(v, bool)
    if t == "number":
        return isinstance(v, (int, float)) and not isinstance(v, bool)
    return isinstance(v, _PY[t])


def validate(schema: dict, value: Any, path: str = "$") -> list[str]:
    """Where `value` breaks `schema` (a schema in the subset); empty when it fits."""
    if "anyOf" in schema or "oneOf" in schema:
        subs = schema.get("anyOf") or schema.get("oneOf")
        return [] if any(not validate(s, value, path) for s in subs) else [f"{path}: matches none of the options"]
    if "const" in schema and value != schema["const"]:
        return [f"{path}: is not {schema['const']!r}"]
    if "enum" in schema:
        # `True == 1` in Python: compare type and value, as JSON does.
        if not any(type(value) is type(e) and value == e for e in schema["enum"]):
            return [f"{path}: {value!r} is not one of the allowed values"]
    types = _types(schema)
    if types and not any(_is(t, value) for t in types):
        return [f"{path}: expected {'/'.join(sorted(types))}, got {type(value).__name__}"]
    out = []
    if isinstance(value, dict):
        props = schema.get("properties") or {}
        out += [f"{path}: missing {k}" for k in schema.get("required") or () if k not in value]
        if schema.get("additionalProperties") is False:
            out += [f"{path}: unexpected {k}" for k in value if k not in props]
        for k, v in value.items():
            if k in props:
                out += validate(props[k], v, f"{path}.{k}")
    elif isinstance(value, list):
        if "maxItems" in schema and len(value) > schema["maxItems"]:
            out.append(f"{path}: more than {schema['maxItems']} items")
        if "minItems" in schema and len(value) < schema["minItems"]:
            out.append(f"{path}: fewer than {schema['minItems']} items")
        if isinstance(schema.get("items"), dict):
            for i, v in enumerate(value):
                out += validate(schema["items"], v, f"{path}[{i}]")
    elif isinstance(value, str):
        if "maxLength" in schema and len(value) > schema["maxLength"]:
            out.append(f"{path}: longer than {schema['maxLength']}")
        if "minLength" in schema and len(value) < schema["minLength"]:
            out.append(f"{path}: shorter than {schema['minLength']}")
        if "pattern" in schema and not re.search(schema["pattern"], value):
            out.append(f"{path}: doesn't match {schema['pattern']}")
    elif _is("number", value):
        if "minimum" in schema and value < schema["minimum"]:
            out.append(f"{path}: below {schema['minimum']}")
        if "maximum" in schema and value > schema["maximum"]:
            out.append(f"{path}: above {schema['maximum']}")
    return out
