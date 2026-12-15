"""Synthetic Android key-attestation chains for tests (T5.3): a test root and intermediate standing in for
Google's, and a leaf for any P-256 public key carrying a KeyDescription we choose."""

from __future__ import annotations

import base64
import datetime as dt
from dataclasses import dataclass, field

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID

from fieldvoice_api.attestation import KEY_DESCRIPTION_OID

PACKAGE = "fieldvoice.app.fieldcrew"
DIGEST = "ab" * 32
NOW = dt.datetime(2026, 12, 14, 12, 0, tzinfo=dt.UTC)

# ---- DER encoding ------------------------------------------------------------------------------


def _len(n: int) -> bytes:
    if n < 0x80:
        return bytes([n])
    b = n.to_bytes((n.bit_length() + 7) // 8, "big")
    return bytes([0x80 | len(b)]) + b


def tlv(tag: bytes, content: bytes) -> bytes:
    return tag + _len(len(content)) + content


def integer(v: int, tag: bytes = b"\x02") -> bytes:
    return tlv(tag, v.to_bytes(max(1, (v.bit_length() + 8) // 8), "big", signed=True))


def enum(v: int) -> bytes:
    return integer(v, b"\x0a")


def octets(b: bytes) -> bytes:
    return tlv(b"\x04", b)


def boolean(v: bool) -> bytes:
    return tlv(b"\x01", b"\xff" if v else b"\x00")


def seq(*items: bytes) -> bytes:
    return tlv(b"\x30", b"".join(items))


def der_set(*items: bytes) -> bytes:
    return tlv(b"\x31", b"".join(sorted(items)))


def explicit(n: int, inner: bytes) -> bytes:
    """[n] EXPLICIT, context-specific and constructed; high tag numbers in base 128."""
    if n < 31:
        return tlv(bytes([0xA0 | n]), inner)
    digits = []
    while True:
        digits.insert(0, n & 0x7F)
        n >>= 7
        if not n:
            break
    tag = bytes([0xBF] + [d | 0x80 for d in digits[:-1]] + [digits[-1]])
    return tlv(tag, inner)


# ---- KeyDescription ----------------------------------------------------------------------------

@dataclass
class Attest:
    challenge: bytes
    level: int = 1                      # 0 Software, 1 TrustedEnvironment, 2 StrongBox
    packages: tuple[str, ...] = (PACKAGE,)
    digests: tuple[str, ...] = (DIGEST,)
    origin: int = 0                     # 0 GENERATED, 2 IMPORTED
    locked: bool = True
    boot_state: int = 0                 # 0 Verified
    root_of_trust: bool = True
    patch: int = 202611

    def der(self) -> bytes:
        app_id = seq(der_set(*(seq(octets(p.encode()), integer(1)) for p in self.packages)),
                     der_set(*(octets(bytes.fromhex(d)) for d in self.digests)))
        sw = seq(explicit(709, octets(app_id)))
        hw_fields = [explicit(1, der_set(integer(2))), explicit(2, integer(3)), explicit(702, integer(self.origin))]
        if self.root_of_trust:
            hw_fields.append(explicit(704, seq(octets(b"\x11" * 32), boolean(self.locked), enum(self.boot_state),
                                                octets(b"\x22" * 32))))
        hw_fields += [explicit(705, integer(160000)), explicit(706, integer(self.patch))]
        hw = seq(*hw_fields)
        if self.level == 0:  # a software Keystore enforces everything itself
            sw, hw = seq(*hw_fields, explicit(709, octets(app_id))), seq()
        return seq(integer(400), enum(self.level), integer(400), enum(self.level), octets(self.challenge), octets(b""),
                   sw, hw)


# ---- certificates ------------------------------------------------------------------------------

def _name(cn: str) -> x509.Name:
    return x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, cn)])


def _cert(subject: str, issuer: str, pub, signer, serial: int, ca: bool, ext: bytes | None = None,
          not_before: dt.datetime = NOW - dt.timedelta(days=30), not_after: dt.datetime = NOW + dt.timedelta(days=30)):
    b = (x509.CertificateBuilder().subject_name(_name(subject)).issuer_name(_name(issuer)).public_key(pub)
         .serial_number(serial).not_valid_before(not_before).not_valid_after(not_after)
         .add_extension(x509.BasicConstraints(ca=ca, path_length=None), critical=True))
    if ext is not None:
        b = b.add_extension(x509.UnrecognizedExtension(KEY_DESCRIPTION_OID, ext), critical=False)
    return b.sign(signer, hashes.SHA256())


@dataclass
class TestCa:
    """A root and an intermediate. `roots` is what an Attestor built for tests trusts."""
    __test__ = False  # not a pytest class
    name: str = "Test Attestation Root"
    root_key: ec.EllipticCurvePrivateKey = field(default_factory=lambda: ec.generate_private_key(ec.SECP256R1()))
    int_key: ec.EllipticCurvePrivateKey = field(default_factory=lambda: ec.generate_private_key(ec.SECP256R1()))
    root_serial: int = 0x1001
    int_serial: int = 0x2002

    def __post_init__(self):
        self.root = _cert(self.name, self.name, self.root_key.public_key(), self.root_key, self.root_serial, True,
                          not_before=NOW - dt.timedelta(days=3650), not_after=NOW + dt.timedelta(days=3650))

    @property
    def root_spki(self) -> bytes:
        return self.root.public_key().public_bytes(serialization.Encoding.DER,
                                                   serialization.PublicFormat.SubjectPublicKeyInfo)

    def chain(self, device_pub, attest: Attest, *, leaf_serial: int = 1, int_not_after: dt.datetime | None = None,
              ext_on_intermediate: bool = False, leaf_signer=None, include_root: bool = True) -> list[str]:
        inter = _cert("Test Attestation Intermediate", self.name, self.int_key.public_key(), self.root_key,
                      self.int_serial, True, ext=attest.der() if ext_on_intermediate else None,
                      not_after=int_not_after or NOW + dt.timedelta(days=30))
        leaf = _cert("Android Keystore Key", "Test Attestation Intermediate", device_pub, leaf_signer or self.int_key,
                     leaf_serial, False, ext=attest.der(), not_before=dt.datetime(1970, 1, 1, tzinfo=dt.UTC),
                     not_after=dt.datetime(2048, 1, 1, tzinfo=dt.UTC))
        certs = [leaf, inter] + ([self.root] if include_root else [])
        return [base64.b64encode(c.public_bytes(serialization.Encoding.DER)).decode() for c in certs]
