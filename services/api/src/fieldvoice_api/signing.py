"""Signed manifest and signed receipt (plan 13 T5.4, 10 §6.4, 12 R4).

**Manifest.** The phone signs the sealed manifest with its device key `K_dev`: a detached compact JWS
(RFC 7515 Appendix F), ES256, whose payload is the manifest's RFC 8785 (JCS) bytes. Finalize carries it as
`manifest_jws`, and the API checks it against the key the session's device enrolled with, so a manifest is
accepted only from the device that recorded the session.

**Receipt.** The API signs the finalize receipt with an org-scoped P-256 key: a compact JWS whose payload is
the JCS form of the receipt's other fields. The phone pins the key's public half at enrolment (`receipt_key`
in the registration response) and trusts no other.

Keys live in `app.receipt_key` as (org, version, kid, public JWK, endorsement). The private half is not
stored: it is derived from `FV_RECEIPT_KEY_SECRET` with HKDF over (org, version), and the stored kid (the
key's RFC 7638 thumbprint) proves the derivation still gives the same key. A changed secret therefore fails
loudly instead of signing with a key no phone pinned. A production deployment would hold these keys in a
KMS; the table and the endorsement chain stay the same.

**Rotation** (`fieldvoice-admin rotate-receipt-key`) adds version n+1 with an *endorsement*: a JWS by
version n over the new key. Every receipt carries the org's endorsements, so a phone that meets an
unknown kid walks them from the key it pinned, without another request (the upload-only token reads
nothing, 12 R5); a key nobody endorsed is never trusted. So a rotation is a signed update, never a silent
change.
"""

from __future__ import annotations

import base64
import binascii
import json
from dataclasses import dataclass
from typing import Any

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature, encode_dss_signature
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

from .digest import jcs
from .dpop import b64u, jwk_thumbprint

MANIFEST_TYP = "fv-manifest+jws"
PHOTO_TYP = "fv-photo+jws"   # a photo's manifest (plan 3.4): a separate typ, so one can't pass for the other
RECEIPT_TYP = "fv-receipt+jws"
ENDORSEMENT_TYP = "fv-receipt-key+jws"
UPLOAD_KEY_TYP = "fv-upload-key+jws"
WIPE_TYP = "fv-wipe+jws"           # the org's order to a revoked phone to erase itself (T8.19, 10 §6.6)
WIPE_ACK_TYP = "fv-wipe-ack+jws"   # the phone's word, signed by its device key, that it did
HPKE_ALG = "HPKE-Base-P256-SHA256-AES256GCM"
_N = int("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16)  # P-256 group order


class SignatureError(ValueError):
    """A JWS that doesn't verify; the message says why."""


def b64u_decode(s: str) -> bytes:
    if "=" in s or "+" in s or "/" in s:
        raise SignatureError("not base64url without padding")
    try:
        return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))
    except (binascii.Error, ValueError) as e:
        raise SignatureError("not base64url") from e


# ---- ES256 JWS ---------------------------------------------------------------------------------


def sign_jws(key: ec.EllipticCurvePrivateKey, header: dict[str, Any], payload: bytes, detached: bool = False) -> str:
    h = b64u(json.dumps({"alg": "ES256", **header}, separators=(",", ":")).encode())
    p = b64u(payload)
    r, s = decode_dss_signature(key.sign(f"{h}.{p}".encode(), ec.ECDSA(hashes.SHA256())))
    sig = b64u(r.to_bytes(32, "big") + s.to_bytes(32, "big"))
    return f"{h}..{sig}" if detached else f"{h}.{p}.{sig}"


def verify_jws(pub: ec.EllipticCurvePublicKey, compact: str, typ: str,
               detached_payload: bytes | None = None) -> tuple[dict[str, Any], bytes]:
    """(header, payload) of an ES256 compact JWS signed by [pub]. With [detached_payload], the payload
    segment must be empty and the signature covers those bytes."""
    if not isinstance(compact, str) or compact.count(".") != 2 or len(compact) > 64 * 1024:
        raise SignatureError("not a compact JWS")
    h64, p64, s64 = compact.split(".")
    try:
        header = json.loads(b64u_decode(h64))
    except (UnicodeDecodeError, json.JSONDecodeError) as e:
        raise SignatureError("header is not JSON") from e
    if not isinstance(header, dict) or header.get("alg") != "ES256":
        raise SignatureError("alg must be ES256")
    if header.get("typ") != typ:
        raise SignatureError(f"typ must be {typ}")
    if "crit" in header or "b64" in header:
        raise SignatureError("crit and b64 are not supported")
    if detached_payload is not None:
        if p64:
            raise SignatureError("the payload must be detached")
        payload, p64 = detached_payload, b64u(detached_payload)
    else:
        payload = b64u_decode(p64)
    sig = b64u_decode(s64)
    if len(sig) != 64:
        raise SignatureError("ES256 signatures are 64 bytes")
    der = encode_dss_signature(int.from_bytes(sig[:32], "big"), int.from_bytes(sig[32:], "big"))
    try:
        pub.verify(der, f"{h64}.{p64}".encode(), ec.ECDSA(hashes.SHA256()))
    except InvalidSignature as e:
        raise SignatureError("signature does not verify") from e
    return header, payload


def jwk_of(pub: ec.EllipticCurvePublicKey) -> dict[str, str]:
    n = pub.public_numbers()
    return {"kty": "EC", "crv": "P-256", "x": b64u(n.x.to_bytes(32, "big")), "y": b64u(n.y.to_bytes(32, "big"))}


def public_key_of(jwk: dict[str, str]) -> ec.EllipticCurvePublicKey:
    if jwk.get("kty") != "EC" or jwk.get("crv") != "P-256":
        raise SignatureError("not a P-256 JWK")
    x, y = (int.from_bytes(b64u_decode(jwk[c]), "big") for c in ("x", "y"))
    try:
        return ec.EllipticCurvePublicNumbers(x, y, ec.SECP256R1()).public_key()
    except ValueError as e:
        raise SignatureError("not a point on P-256") from e


# ---- manifest ----------------------------------------------------------------------------------


def verify_manifest(spki: bytes | None, manifest_jws: str, manifest: dict[str, Any], typ: str = MANIFEST_TYP) -> None:
    """Raises SignatureError unless [manifest_jws] is the enrolled device key's detached ES256 JWS over
    the manifest's JCS bytes."""
    verify_jws(device_public_key(spki), manifest_jws, typ, detached_payload=jcs(manifest))


def device_public_key(spki: bytes | None) -> ec.EllipticCurvePublicKey:
    """The P-256 key a device enrolled with (its SPKI); SignatureError if it has none or another kind."""
    if not spki:
        raise SignatureError("the device enrolled without a public key")
    try:
        pub = serialization.load_der_public_key(spki)
    except ValueError as e:
        raise SignatureError("the device's enrolled key is not a public key") from e
    if not isinstance(pub, ec.EllipticCurvePublicKey) or pub.curve.name != "secp256r1":
        raise SignatureError("the device's enrolled key is not P-256")
    return pub


# ---- org receipt keys --------------------------------------------------------------------------


def derive_key(secret: str, org_id: str, version: int) -> ec.EllipticCurvePrivateKey:
    """The org's receipt key [version]: HKDF-SHA256 over (org, version) to 48 bytes, reduced into [1, n-1]
    (the 128 extra bits make the bias negligible, as in FIPS 186-5 A.2.1)."""
    if not secret:
        raise ValueError("FV_RECEIPT_KEY_SECRET is not set")
    okm = HKDF(algorithm=hashes.SHA256(), length=48, salt=b"fieldvoice receipt key v1",
               info=f"{org_id}:{version}".encode()).derive(secret.encode())
    return ec.derive_private_key(int.from_bytes(okm, "big") % (_N - 1) + 1, ec.SECP256R1())


def endorsement(prev: ec.EllipticCurvePrivateKey, prev_kid: str, org_id: str, version: int,
                jwk: dict[str, str]) -> str:
    """Version n's JWS over version n+1 (its kid, version and JWK): what makes a rotation a signed update."""
    body = {"org_id": org_id, "version": version, "kid": jwk_thumbprint(jwk), "jwk": jwk}
    return sign_jws(prev, {"typ": ENDORSEMENT_TYP, "kid": prev_kid}, jcs(body))


@dataclass(frozen=True)
class OrgKey:
    org_id: str
    version: int
    kid: str
    jwk: dict[str, str]
    private: ec.EllipticCurvePrivateKey

    def public(self) -> dict[str, Any]:
        return {"kid": self.kid, "jwk": self.jwk}

    def sign_receipt(self, fields: dict[str, Any]) -> str:
        return sign_jws(self.private, {"typ": RECEIPT_TYP, "kid": self.kid}, jcs(fields))

    def sign_upload_key(self, kid: str, jwk: dict[str, str]) -> str:
        """The org's word that [jwk] is its upload key (T5.7): the phone trusts an upload key only through
        the receipt key it pinned, so a rotation of either is a signed update."""
        return sign_jws(self.private, {"typ": UPLOAD_KEY_TYP, "kid": self.kid},
                        jcs({"org_id": self.org_id, "kid": kid, "jwk": jwk, "alg": HPKE_ALG}))

    def sign_wipe(self, command: dict[str, Any]) -> str:
        """A wipe command (T8.19): its own typ, so no receipt or config can pass for one."""
        return sign_jws(self.private, {"typ": WIPE_TYP, "kid": self.kid}, jcs(command))


class ReceiptKeys:
    """The org's current receipt key, made (version 1) on first use."""

    def __init__(self, secret: str | None) -> None:
        self.secret = secret or ""

    def key(self, org_id: str, version: int, kid: str) -> OrgKey:
        priv = derive_key(self.secret, org_id, version)
        jwk = jwk_of(priv.public_key())
        if jwk_thumbprint(jwk) != kid:
            # The secret changed since this key was made: every phone pinned the old one.
            raise RuntimeError(f"receipt key {version} of org {org_id} doesn't match FV_RECEIPT_KEY_SECRET")
        return OrgKey(org_id, version, kid, jwk, priv)

    async def endorsements(self, conn) -> list[str]:
        """The caller's org's endorsements, oldest first (RLS scopes the rows)."""
        rows = await (await conn.execute(
            "SELECT endorsement FROM app.receipt_key WHERE endorsement IS NOT NULL ORDER BY version")).fetchall()
        return [r["endorsement"] for r in rows]

    async def current(self, conn, org_id) -> OrgKey:
        org = str(org_id)
        row = await (await conn.execute(
            "SELECT version, kid FROM app.receipt_key WHERE org_id = %s ORDER BY version DESC LIMIT 1",
            (org,))).fetchone()
        if row is None:
            jwk = jwk_of(derive_key(self.secret, org, 1).public_key())
            await conn.execute(
                """INSERT INTO app.receipt_key (org_id, version, kid, jwk) VALUES (%s, 1, %s, %s)
                   ON CONFLICT DO NOTHING""", (org, jwk_thumbprint(jwk), json.dumps(jwk)))
            row = await (await conn.execute(
                "SELECT version, kid FROM app.receipt_key WHERE org_id = %s ORDER BY version DESC LIMIT 1",
                (org,))).fetchone()
        return self.key(org, row["version"], row["kid"])
