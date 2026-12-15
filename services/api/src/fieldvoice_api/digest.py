"""RFC 9530 `Repr-Digest` and RFC 8785 (JCS) canonical JSON."""

from __future__ import annotations

import base64
import binascii
import json
import math
from decimal import Decimal
from typing import Any

from .problems import ApiError


def parse_repr_digest(header: str | None) -> bytes:
    """The sha-256 member of a `Repr-Digest` Structured Field Dictionary, as 32 raw bytes.

    Other algorithms are ignored; a header without a valid sha-256 member is a 400.
    """
    if not header:
        raise ApiError(400, "invalid_request", "Repr-Digest with sha-256 is required")
    for member in header.split(","):
        key, sep, value = member.strip().partition("=")
        if key.strip().lower() != "sha-256" or not sep:
            continue
        value = value.strip().split(";", 1)[0]  # drop SF parameters
        if len(value) >= 2 and value[0] == ":" and value[-1] == ":":
            try:
                raw = base64.b64decode(value[1:-1], validate=True)
            except (binascii.Error, ValueError):
                break
            if len(raw) == 32:
                return raw
        break
    raise ApiError(400, "invalid_request", "Repr-Digest must be sha-256=:<base64 of 32 bytes>:")


def repr_digest(sha256: bytes) -> str:
    return f"sha-256=:{base64.b64encode(sha256).decode()}:"


def es_number(x: float) -> str:
    """ECMAScript `Number.prototype.toString` (RFC 8785 §3.2.2.3): the shortest digits that round-trip."""
    if math.isnan(x) or math.isinf(x):
        raise ValueError("JCS has no NaN or Infinity")
    if x == 0:
        return "0"  # also -0
    sign = "-" if x < 0 else ""
    # repr is the shortest round-trip form, nearest to x on ties (the same rule as ECMAScript)
    _, digits, exp = Decimal(repr(abs(x))).as_tuple()
    s = "".join(map(str, digits)).rstrip("0")
    exp += len(digits) - len(s)
    s = s.lstrip("0")
    k, n = len(s), len(s) + exp  # x = 0.s × 10^n
    if k <= n <= 21:
        out = s + "0" * (n - k)
    elif 0 < n <= 21:
        out = s[:n] + "." + s[n:]
    elif -6 < n <= 0:
        out = "0." + "0" * -n + s
    else:
        e = n - 1
        out = s[0] + ("." + s[1:] if k > 1 else "") + "e" + ("+" if e >= 0 else "-") + str(abs(e))
    return sign + out


def _string(s: str) -> str:
    # json.dumps escapes exactly what JCS does: \" \\ \b \f \n \r \t, other controls as \u00xx
    return json.dumps(s, ensure_ascii=False)


def _write(node: Any, out: list[str]) -> None:
    if node is None or node is True or node is False:
        out.append("null" if node is None else "true" if node else "false")
    elif isinstance(node, str):
        out.append(_string(node))
    elif isinstance(node, (int, float)):
        try:
            out.append(es_number(float(node)))
        except OverflowError as e:
            raise ValueError("JCS numbers are IEEE 754 doubles") from e
    elif isinstance(node, dict):
        out.append("{")
        # keys by UTF-16 code units (RFC 8785 §3.2.3), not code points
        for i, k in enumerate(sorted(node, key=lambda k: k.encode("utf-16-be", "surrogatepass"))):
            if not isinstance(k, str):
                raise ValueError("JCS object keys are strings")
            out.append("," if i else "")
            out.append(_string(k))
            out.append(":")
            _write(node[k], out)
        out.append("}")
    elif isinstance(node, (list, tuple)):
        out.append("[")
        for i, v in enumerate(node):
            out.append("," if i else "")
            _write(v, out)
        out.append("]")
    else:
        raise ValueError(f"JCS can't encode {type(node).__name__}")


def jcs(node: Any) -> bytes:
    """RFC 8785 canonical bytes: keys sorted by UTF-16 code units, no whitespace, UTF-8, numbers as
    ECMAScript prints them. The manifest's signature (T5.4) is over these bytes, so they must equal the
    phone's (`fieldvoice.core.model.Jcs`) to the byte: both are tested on the RFC's vectors."""
    out: list[str] = []
    _write(node, out)
    return "".join(out).encode("utf-8")
