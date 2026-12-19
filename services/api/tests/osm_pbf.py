"""A minimal OpenStreetMap PBF writer for tests: plain nodes and ways in one zlib-compressed block, the
format of a Geofabrik extract (https://wiki.openstreetmap.org/wiki/PBF_Format). Synthetic data only."""

from __future__ import annotations

import struct
import zlib


def _varint(n: int) -> bytes:
    out = bytearray()
    while True:
        b = n & 0x7F
        n >>= 7
        if n:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)


def _zigzag(n: int) -> int:
    return (n << 1) ^ (n >> 63)


def _field(num: int, wire: int, payload: bytes | int) -> bytes:
    key = _varint((num << 3) | wire)
    if wire == 0:
        return key + _varint(payload)  # type: ignore[arg-type]
    return key + _varint(len(payload)) + payload  # type: ignore[arg-type]


def _packed(num: int, values: list[int]) -> bytes:
    return _field(num, 2, b"".join(_varint(v) for v in values)) if values else b""   # GDAL refuses empty ones


def _blob(kind: str, message: bytes) -> bytes:
    blob = _field(2, 0, len(message)) + _field(3, 2, zlib.compress(message))
    header = _field(1, 2, kind.encode()) + _field(3, 0, len(blob))
    return struct.pack(">I", len(header)) + header + blob


def write_pbf(path, nodes: list[tuple[int, float, float, dict]], ways: list[tuple[int, list[int], dict]]) -> None:
    """nodes: (id, lon, lat, tags); ways: (id, node ids, tags)."""
    strings = [""]
    index: dict[str, int] = {}

    def sid(s: str) -> int:
        if s not in index:
            index[s] = len(strings)
            strings.append(s)
        return index[s]

    group = b""
    for nid, lon, lat, tags in nodes:
        keys, vals = [sid(k) for k in tags], [sid(v) for v in tags.values()]
        node = (_field(1, 0, _zigzag(nid)) + _packed(2, keys) + _packed(3, vals)
                + _field(8, 0, _zigzag(round(lat * 1e7))) + _field(9, 0, _zigzag(round(lon * 1e7))))
        group += _field(1, 2, node)
    for wid, refs, tags in ways:
        keys, vals = [sid(k) for k in tags], [sid(v) for v in tags.values()]
        deltas = [_zigzag(r - (refs[i - 1] if i else 0)) for i, r in enumerate(refs)]
        group += _field(3, 2, _field(1, 0, wid) + _packed(2, keys) + _packed(3, vals) + _packed(8, deltas))
    table = b"".join(_field(1, 2, s.encode()) for s in strings)
    block = _field(1, 2, table) + _field(2, 2, group)
    header = _field(4, 2, b"OsmSchema-V0.6")
    with open(path, "wb") as f:
        f.write(_blob("OSMHeader", header) + _blob("OSMData", block))
