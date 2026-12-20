"""The offline licence (plan 6.6): Ed25519-signed JSON, checked on the appliance, never enforced by a lockout.

The appliance makes no outbound connections, so there is no licence server. The vendor signs a licence file
offline and the utility installs it (`birdseye licence install`, or `FV_LICENCE_FILE`):

    {"licence": {"version": 1, "id": "lic_…", "licensee": "…", "issued_at": "YYYY-MM-DD",
                 "expires_at": "YYYY-MM-DD", "install_id": "…" | null, "features": […], "users": n | null},
     "kid": "<RFC 7638 thumbprint of the vendor's Ed25519 key>",
     "sig": "<base64url Ed25519 signature over the RFC 8785 bytes of `licence`>"}

The appliance trusts the Ed25519 public keys in `FV_LICENCE_KEYS_FILE` (a JWKS of OKP keys shipped in the
signed release bundle). `install_id`, when set, binds the licence to one appliance (`FV_INSTALL_ID`).

**Nothing is ever locked.** A missing, bad, mis-bound or expired licence only changes what `GET /licence`
reports, which the dashboard shows as a banner: a utility in the middle of a storm keeps every function.
Expiry is a date: the licence is good through the whole of `expires_at` (UTC) and the banner warns from
`WARN_DAYS` days before.
"""

from __future__ import annotations

import json
import re
from dataclasses import dataclass
from datetime import UTC, date, datetime
from pathlib import Path
from typing import Any

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey, Ed25519PublicKey
from fastapi import APIRouter, Depends, Request

from .access import permit
from .db import Principal
from .digest import jcs
from .dpop import b64u
from .signing import SignatureError, b64u_decode

router = APIRouter(tags=["operations"])

WARN_DAYS = 30
ID = re.compile(r"^lic_[0-9a-z]{8,40}$")
FIELDS = ("version", "id", "licensee", "issued_at", "expires_at", "install_id", "features", "users")


class LicenceError(ValueError):
    """The licence file can't be trusted. The appliance carries on; the banner says why."""


def jwk_of(pub: Ed25519PublicKey) -> dict[str, str]:
    raw = pub.public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
    return {"kty": "OKP", "crv": "Ed25519", "x": b64u(raw)}


def thumbprint(jwk: dict[str, str]) -> str:
    """RFC 7638 for an OKP key: SHA-256 over {"crv","kty","x"} in that order."""
    import hashlib

    canon = json.dumps({"crv": jwk["crv"], "kty": jwk["kty"], "x": jwk["x"]}, separators=(",", ":"))
    return b64u(hashlib.sha256(canon.encode()).digest())


def load_keys(path: str | Path | None) -> dict[str, Ed25519PublicKey]:
    """{kid: key} from a JWKS file; empty when none is configured (then every licence reads as untrusted)."""
    if not path:
        return {}
    out = {}
    for k in json.loads(Path(path).read_text()).get("keys", []):
        if k.get("kty") != "OKP" or k.get("crv") != "Ed25519":
            raise LicenceError("licence keys must be Ed25519 (OKP) JWKs")
        raw = b64u_decode(k["x"])
        if len(raw) != 32:
            raise LicenceError("an Ed25519 key is 32 bytes")
        out[thumbprint(k)] = Ed25519PublicKey.from_public_bytes(raw)
    return out


def check_body(lic: Any) -> None:
    if not isinstance(lic, dict) or set(lic) != set(FIELDS):
        raise LicenceError(f"a licence has exactly the fields {', '.join(FIELDS)}")
    if lic["version"] != 1:
        raise LicenceError("unknown licence version")
    if not isinstance(lic["id"], str) or not ID.match(lic["id"]):
        raise LicenceError("id must look like lic_…")
    if not isinstance(lic["licensee"], str) or not 0 < len(lic["licensee"]) <= 200:
        raise LicenceError("licensee must be 1–200 characters")
    try:
        if date.fromisoformat(lic["issued_at"]) > date.fromisoformat(lic["expires_at"]):
            raise LicenceError("expires_at is before issued_at")
    except (TypeError, ValueError) as e:
        raise LicenceError("issued_at and expires_at must be YYYY-MM-DD") from e
    if lic["install_id"] is not None and not (isinstance(lic["install_id"], str) and lic["install_id"]):
        raise LicenceError("install_id must be a string or null")
    if not isinstance(lic["features"], list) or not all(isinstance(f, str) for f in lic["features"]):
        raise LicenceError("features must be a list of strings")
    if lic["users"] is not None and not (isinstance(lic["users"], int) and lic["users"] > 0):
        raise LicenceError("users must be a positive whole number or null")


def verify(raw: bytes, keys: dict[str, Ed25519PublicKey]) -> tuple[dict[str, Any], str]:
    """The licence body and the key id, or LicenceError. Says nothing about dates or binding: see status()."""
    try:
        doc = json.loads(raw)
    except (ValueError, UnicodeDecodeError) as e:
        raise LicenceError("the licence file is not JSON") from e
    if not isinstance(doc, dict) or set(doc) != {"licence", "kid", "sig"}:
        raise LicenceError("a licence file has exactly licence, kid and sig")
    if not keys:
        raise LicenceError("this appliance has no licence keys configured (FV_LICENCE_KEYS_FILE)")
    if doc["kid"] not in keys:
        raise LicenceError("the licence is signed by a key this appliance doesn't trust")
    try:
        sig = b64u_decode(doc["sig"]) if isinstance(doc["sig"], str) else b""
    except SignatureError as e:
        raise LicenceError("sig is not base64url") from e
    lic = doc["licence"]
    try:
        keys[doc["kid"]].verify(sig, jcs(lic))
    except (InvalidSignature, TypeError, ValueError) as e:
        raise LicenceError("the licence's signature is bad") from e
    check_body(lic)
    return lic, doc["kid"]


def sign(key_pem: str | Path, lic: dict[str, Any]) -> dict[str, Any]:
    """The vendor's side: the licence file for `lic`. Never run on an appliance; the key stays with the vendor."""
    check_body(lic)
    key = serialization.load_pem_private_key(Path(key_pem).read_bytes(), None)
    if not isinstance(key, Ed25519PrivateKey):
        raise LicenceError("a licence key is Ed25519")
    return {"licence": lic, "kid": thumbprint(jwk_of(key.public_key())), "sig": b64u(key.sign(jcs(lic)))}


@dataclass(frozen=True)
class Status:
    state: str              # valid, expiring, expired, missing, invalid, other_install
    licence: dict[str, Any] | None
    days_left: int | None   # days after today through expires_at; negative once expired
    reason: str | None

    def render(self) -> dict[str, Any]:
        lic = self.licence or {}
        return {"state": self.state, "locked": False, "id": lic.get("id"), "licensee": lic.get("licensee"),
                "issued_at": lic.get("issued_at"), "expires_at": lic.get("expires_at"),
                "days_left": self.days_left, "features": lic.get("features", []), "users": lic.get("users"),
                "banner": banner(self)}


def status(raw: bytes | None, keys: dict[str, Ed25519PublicKey], install_id: str | None,
           today: date | None = None) -> Status:
    if raw is None:
        return Status("missing", None, None, "no licence is installed")
    try:
        lic, _ = verify(raw, keys)
    except LicenceError as e:
        return Status("invalid", None, None, str(e))
    if lic["install_id"] is not None and lic["install_id"] != install_id:
        return Status("other_install", lic, None, "the licence was issued for another appliance")
    today = today or datetime.now(UTC).date()
    left = (date.fromisoformat(lic["expires_at"]) - today).days
    state = "expired" if left < 0 else "expiring" if left <= WARN_DAYS else "valid"
    return Status(state, lic, left, None)


def banner(s: Status) -> dict[str, str] | None:
    """What the dashboard shows on every page; None when there's nothing to say. Never blocks anything."""
    tail = " Birdseye keeps working; ask your vendor for a licence file."
    if s.state == "valid":
        return None
    if s.state == "expiring":
        when = "today" if s.days_left == 0 else f"in {s.days_left} day{'s' * (s.days_left != 1)}"
        return {"level": "info", "message": f"The Birdseye licence expires {when} ({s.licence['expires_at']})."}
    if s.state == "expired":
        return {"level": "warning", "message": f"The Birdseye licence expired on {s.licence['expires_at']}." + tail}
    if s.state == "other_install":
        return {"level": "warning", "message": "The installed licence is for another appliance." + tail}
    if s.state == "missing":
        return {"level": "warning", "message": "No Birdseye licence is installed." + tail}
    return {"level": "warning", "message": f"The Birdseye licence can't be checked: {s.reason}." + tail}


class _Cache:
    """Re-reads the file and keys only when either changes on disk."""

    def __init__(self) -> None:
        self.stamp: tuple | None = None
        self.raw: bytes | None = None
        self.keys: dict[str, Ed25519PublicKey] = {}
        self.error: str | None = None

    def load(self, licence_file: str | None, keys_file: str | None) -> None:
        def mt(p: str | None) -> tuple:
            try:
                st = Path(p).stat() if p else None
            except OSError:
                st = None
            return (p, st.st_mtime_ns, st.st_size) if st else (p, None, None)

        stamp = (mt(licence_file), mt(keys_file))
        if stamp == self.stamp:
            return
        self.stamp, self.error = stamp, None
        try:
            self.raw = Path(licence_file).read_bytes() if licence_file and stamp[0][1] is not None else None
        except OSError:
            self.raw = None
        try:
            self.keys = load_keys(keys_file) if keys_file and stamp[1][1] is not None else {}
        except (LicenceError, SignatureError, ValueError, KeyError) as e:
            self.keys, self.error = {}, f"the licence key file is unreadable ({e})"


_cache = _Cache()


def current(settings: Any, today: date | None = None) -> Status:
    _cache.load(settings.licence_file, settings.licence_keys_file)
    if _cache.error and _cache.raw is not None:
        return Status("invalid", None, None, _cache.error)
    return status(_cache.raw, _cache.keys, settings.install_id, today)


@router.get("/licence", operation_id="getLicence")
async def get_licence(request: Request, p: Principal = Depends(permit("licence.read"))) -> dict[str, Any]:
    return current(request.app.state.settings).render()
