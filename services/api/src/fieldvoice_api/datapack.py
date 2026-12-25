"""Signed offline data packs (plan phase 1.5): public data the appliance can't download, brought in as a file.

The appliance makes no outbound connections, so public datasets (critical facilities: hospitals, water and
wastewater plants, police and fire stations, prisons) arrive as a **data pack**, built offline by the
vendor and checked on the appliance:

    pack.zip
      manifest.jws     ES256 compact JWS, typ `fv-datapack+jws`, over the JCS of
                       {pack, kind, version, title, source, source_date, licence, files: {name: sha256 hex}}
      data.geojson     one Feature per facility: properties `id`, `name`, `category`

The appliance trusts the public keys in its data-pack key file (`FV_DATAPACK_KEYS_FILE`, a JWKS shipped in
the signed release bundle). A pack signed by any other key, or whose files don't match the manifest, is
refused before anything is read. `pack` becomes the import's `source`, so a newer version of the same pack
replaces the older one's rows.
"""

from __future__ import annotations

import hashlib
import json
import re
import zipfile
from dataclasses import dataclass
from datetime import date
from pathlib import Path
from typing import Any

from .digest import jcs
from .signing import SignatureError, b64u_decode, jwk_of, public_key_of, sign_jws, verify_jws

TYP = "fv-datapack+jws"
DATA = "data.geojson"
PACK = re.compile(r"^[a-z][a-z0-9_]{0,31}$")
KINDS = ("critical_loads",)
#: A pack's features map to critical loads like this; `source_date` comes from the manifest.
MAPPING = {"external_id": "id", "name": "name", "category": "category"}


class PackError(ValueError):
    """The pack is malformed or untrusted: nothing from it is imported."""


@dataclass(frozen=True)
class Pack:
    manifest: dict[str, Any]
    kid: str
    data: Path       # the extracted, verified data file


def load_keys(path: str | Path | None) -> dict[str, dict]:
    """{kid: jwk} from a JWKS file; empty if no file is configured (then every pack is refused)."""
    if not path:
        return {}
    from .dpop import jwk_thumbprint

    doc = json.loads(Path(path).read_text())
    out = {}
    for k in doc.get("keys", []):
        jwk = {f: k[f] for f in ("kty", "crv", "x", "y")}
        public_key_of(jwk)
        out[jwk_thumbprint(jwk)] = jwk
    return out


def verify(path: Path, keys: dict[str, dict], workdir: Path) -> Pack:
    """Checks the signature and every file hash, and extracts the data file into `workdir`."""
    if not keys:
        raise PackError("this appliance has no data-pack keys configured (FV_DATAPACK_KEYS_FILE)")
    if not zipfile.is_zipfile(path):
        raise PackError("a data pack is a zip file")
    with zipfile.ZipFile(path) as z:
        names = set(z.namelist())
        if "manifest.jws" not in names:
            raise PackError("no manifest.jws in the pack")
        compact = z.read("manifest.jws").decode("ascii", "replace").strip()
        try:
            kid = json.loads(b64u_decode(compact.split(".")[0])).get("kid")
        except (ValueError, IndexError, UnicodeDecodeError) as e:
            raise PackError("manifest.jws is not a compact JWS") from e
        if kid not in keys:
            raise PackError("the pack is signed by a key this appliance doesn't trust")
        try:
            _, payload = verify_jws(public_key_of(keys[kid]), compact, TYP)
        except SignatureError as e:
            raise PackError(f"the pack's signature is bad: {e}") from e
        m = json.loads(payload)
        _check_manifest(m)
        if set(m["files"]) != {DATA} or (names - {"manifest.jws"}) != {DATA}:
            raise PackError(f"a pack holds manifest.jws and {DATA}, nothing else")
        data = z.read(DATA)
    if hashlib.sha256(data).hexdigest() != m["files"][DATA]:
        raise PackError(f"{DATA} doesn't match the signed manifest")
    out = workdir / DATA
    out.write_bytes(data)
    return Pack(m, kid, out)


def _check_manifest(m: Any) -> None:
    if not isinstance(m, dict):
        raise PackError("the manifest is not an object")
    for key in ("pack", "kind", "version", "title", "source", "source_date", "licence", "files"):
        if key not in m:
            raise PackError(f"the manifest has no {key}")
    if not isinstance(m["pack"], str) or not PACK.match(m["pack"]):
        raise PackError("pack must be lower case letters, digits and _")
    if m["kind"] not in KINDS:
        raise PackError(f"kind must be one of {', '.join(KINDS)}")
    try:
        date.fromisoformat(m["source_date"])
    except (TypeError, ValueError) as e:
        raise PackError("source_date must be YYYY-MM-DD") from e
    if not isinstance(m["files"], dict) or not all(
            isinstance(v, str) and re.fullmatch(r"[0-9a-f]{64}", v) for v in m["files"].values()):
        raise PackError("files maps names to SHA-256 hex")


def mapping_for(pack: Pack) -> dict[str, Any]:
    return {**MAPPING, "source_date_value": pack.manifest["source_date"]}


def build(key_pem: str | Path, out: str | Path, *, pack: str, version: str, title: str, source: str,
          source_date: str, licence: str, data: bytes, kind: str = "critical_loads") -> dict:
    """The vendor's side: sign a manifest over `data` (GeoJSON) and write the pack. Returns the manifest."""
    from cryptography.hazmat.primitives import serialization

    from .dpop import jwk_thumbprint

    manifest = {"pack": pack, "kind": kind, "version": version, "title": title, "source": source,
                "source_date": source_date, "licence": licence, "files": {DATA: hashlib.sha256(data).hexdigest()}}
    _check_manifest(manifest)
    key = serialization.load_pem_private_key(Path(key_pem).read_bytes(), None)
    kid = jwk_thumbprint(jwk_of(key.public_key()))
    compact = sign_jws(key, {"typ": TYP, "kid": kid}, jcs(manifest))
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("manifest.jws", compact)
        z.writestr(DATA, data)
    return manifest
