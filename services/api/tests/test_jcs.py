"""RFC 8785 (JCS) on the RFC's own vectors (T5.4). The phone's `JcsTest` reads the same file: the manifest
signature only checks if both sides make the same bytes."""

from __future__ import annotations

import json
import struct

import pytest

from fieldvoice_api.digest import es_number, jcs

from .conftest import SCHEMAS

VECTORS = json.loads((SCHEMAS / "fixtures" / "jcs" / "rfc8785.json").read_text(encoding="utf-8"))


def double(hex_bits: str) -> float:
    return struct.unpack(">d", bytes.fromhex(hex_bits))[0]


@pytest.mark.parametrize("case", VECTORS["numbers"], ids=lambda c: c["ieee754"])
def test_numbers_print_as_ecmascript(case):
    assert es_number(double(case["ieee754"])) == case["expected"]
    assert jcs([double(case["ieee754"])]) == f"[{case['expected']}]".encode()


@pytest.mark.parametrize("bits", VECTORS["not_numbers"])
def test_nan_and_infinity_are_refused(bits):
    with pytest.raises(ValueError):
        jcs(double(bits))


@pytest.mark.parametrize("doc", VECTORS["documents"], ids=lambda d: d["name"])
def test_documents(doc):
    assert jcs(json.loads(doc["input"])) == doc["expected"].encode("utf-8")


def test_integers_are_doubles():
    assert jcs({"b": 1, "a": [True, None, 2**53, 10**21, -0.0, 1.0]}) == b'{"a":[true,null,9007199254740992,1e+21,0,1],"b":1}'
