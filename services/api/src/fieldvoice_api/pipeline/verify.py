"""The verifier (plan 2.3, SRV-EXT-2, T6.16, X2): nothing the model extracts is accepted unless the worker
said it, and an asset id must also be one the utility has, near where the worker was.

`check(fields, transcript_text, ...)` returns flags; an empty list means every checked value held up.
A flagged report is never accepted silently: it goes to the worker's review (`pending_review`), the flags
ride along in `fields.verification`, and the flagged slots show low confidence.

    not_in_transcript  a number or id the worker never said (the model made it up, or "corrected" it)
    bad_format         an asset id that doesn't match the org's pattern for that asset type
    unknown_asset      an asset id the register doesn't have
    asset_far          a register asset with that id, but farther than `max_distance_m` from the worker
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any

from .numbers import id_candidates, matches_format, normalize_id, numbers, same

MAX_ASSET_DISTANCE_M = 800.0   # about half a mile: a worker reports what they can see


@dataclass(frozen=True)
class Flag:
    field: str
    reason: str
    detail: str

    def as_dict(self) -> dict[str, str]:
        return {"field": self.field, "reason": self.reason, "detail": self.detail}


@dataclass(frozen=True)
class KnownAsset:
    id: str
    external_id: str
    asset_type: str
    distance_m: float | None   # from the worker's position; None when there was no fix


def numeric_values(fields: dict[str, Any]) -> list[tuple[str, float]]:
    """(pointer, value) for every number in the fields the model filled (not booleans)."""
    out = []

    def walk(v, path):
        if isinstance(v, bool):
            return
        if isinstance(v, (int, float)):
            out.append((path, v))
        elif isinstance(v, dict):
            for k, x in v.items():
                walk(x, f"{path}/{k}")
        elif isinstance(v, list):
            for i, x in enumerate(v):
                walk(x, f"{path}/{i}")

    # A photo's number is an ordinal ("the second photo"), checked against the words by extract.ground.
    walk({k: v for k, v in fields.items() if k not in ("verification", "photo_refs")}, "")
    return out


def check(fields: dict[str, Any], transcript: str, *, id_formats: dict[str, str] | None = None,
          known: dict[str, KnownAsset] | None = None, max_distance_m: float = MAX_ASSET_DISTANCE_M,
          heard: frozenset[str] | set[str] = frozenset()) -> list[Flag]:
    """`known`: register assets by normalized external id (the candidates' lookup); `id_formats`: asset
    type → regular expression from the setup tool (plan 1.6); `heard`: normalized asset ids the phone's
    keyword spotter heard in the report (Rscribe T8.5), said even when the transcript spells them otherwise."""
    flags: list[Flag] = []
    said = numbers(transcript)
    for pointer, value in numeric_values(fields):
        if not any(same(value, n) for n in said):
            flags.append(Flag(pointer, "not_in_transcript", f"{value:g} was not said"))
    asset_id = fields.get("asset_id")
    if asset_id:
        norm = normalize_id(str(asset_id))
        if norm not in id_candidates(transcript) and norm not in heard:
            flags.append(Flag("/asset_id", "not_in_transcript", f"{asset_id} was not said"))
        found = (known or {}).get(norm)
        pattern = (id_formats or {}).get(fields.get("asset_type") or "")
        if found is None and pattern and not matches_format(pattern, str(asset_id)):
            flags.append(Flag("/asset_id", "bad_format", f"{asset_id} doesn't match {pattern}"))
        if found is None:
            flags.append(Flag("/asset_id", "unknown_asset", f"no asset {asset_id} in the register"))
        elif found.distance_m is not None and found.distance_m > max_distance_m:
            flags.append(Flag("/asset_id", "asset_far",
                              f"{found.external_id} is {found.distance_m / 1609.344:.1f} mi from where you were"))
    return flags


KNOWN_SQL = """
SELECT id, external_id, asset_type,
       CASE WHEN %(lon)s::float8 IS NULL THEN NULL
            ELSE ST_Distance(geom, ST_SetSRID(ST_MakePoint(%(lon)s, %(lat)s), 4326)::geography) END AS distance_m,
       upper(regexp_replace(external_id, '[^A-Za-z0-9]', '', 'g')) AS norm
FROM app.asset
WHERE org_id = %(org)s AND retired_at IS NULL
  AND upper(regexp_replace(external_id, '[^A-Za-z0-9]', '', 'g')) = ANY (%(ids)s)
ORDER BY distance_m NULLS LAST"""


async def lookup(conn, org_id, asset_id: str | None, lon: float | None, lat: float | None) -> dict[str, KnownAsset]:
    """The register's assets whose id normalizes to `asset_id`, nearest first (the nearest wins)."""
    if not asset_id:
        return {}
    rows = await (await conn.execute(KNOWN_SQL, {"org": org_id, "ids": [normalize_id(asset_id)],
                                                 "lon": lon, "lat": lat})).fetchall()
    out: dict[str, KnownAsset] = {}
    for r in rows:
        out.setdefault(r["norm"], KnownAsset(r["id"], r["external_id"], r["asset_type"], r["distance_m"]))
    return out


async def id_formats(conn, org_id) -> dict[str, str]:
    rows = await (await conn.execute(
        "SELECT code, attrs->>'pattern' AS pattern FROM app.code_list_item "
        "WHERE org_id = %s AND list = 'asset_id_format' AND active", (org_id,))).fetchall()
    return {r["code"]: r["pattern"] for r in rows if r["pattern"]}
