"""RFC 9530 `Repr-Digest` and RFC 8785 (JCS) canonical JSON."""

from __future__ import annotations

import base64
import binascii
import json
import math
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


def _number(x: float) -> Any:
    if math.isnan(x) or math.isinf(x):
        raise ValueError("JCS has no NaN or Infinity")
    return int(x) if x.is_integer() and abs(x) < 2**53 else x


def _prepare(node: Any) -> Any:
    if isinstance(node, dict):
        return {k: _prepare(v) for k, v in node.items()}
    if isinstance(node, list):
        return [_prepare(v) for v in node]
    if isinstance(node, float):
        return _number(node)
    return node


def jcs(node: Any) -> bytes:
    """RFC 8785 canonical bytes: sorted keys, no whitespace, UTF-8, shortest round-trip numbers.

    Exact for everything a manifest holds (strings, integers, booleans). Key order is by code point,
    which differs from JCS's UTF-16 order only for keys outside the BMP.
    """
    return json.dumps(_prepare(node), sort_keys=True, separators=(",", ":"), ensure_ascii=False,
                      allow_nan=False).encode("utf-8")
