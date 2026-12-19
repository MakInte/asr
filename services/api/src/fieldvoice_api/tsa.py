"""A local RFC 3161 time-stamp authority (plan 5.4, SRV-SEC-5): no outside TSA, no network.

`TimeStampAuthority.stamp(digest)` returns a DER TimeStampToken: CMS SignedData (RFC 5652) whose content is
a TSTInfo over the sha-256 `digest`, signed with ECDSA P-256 / SHA-256, carrying the TSA certificate and
the signed attributes contentType, messageDigest and signingCertificateV2 (RFC 5816). `openssl ts -verify`
accepts it with the certificate as CA file; `verify` here and `tools/birdseye-verify.py` check it without
OpenSSL.

**Keys.** The signer is anything with `sign(data, ECDSA(SHA256))` and a P-256 public key. Here it is a PEM
file (`FV_TSA_KEY_FILE`, with `FV_TSA_CERT_FILE`), which suits development and a box whose disk is
encrypted; `fieldvoice-admin tsa-init DIR` makes a key and a self-signed certificate with the critical
extended key usage timeStamping that RFC 3161 §2.3 asks for. A TPM-held key is the production target and
is not built: it would be another signer behind the same two methods, and the certificate stays the same.

The DER encoder and parser cover only what tokens use. They are small on purpose: no ASN.1 library.
"""

from __future__ import annotations

import hashlib
import os
import secrets
import uuid
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from pathlib import Path

from cryptography import x509
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID

# A UUID-based OID (X.667, arc 2.25): ours without registering an enterprise number. Fixed for good.
POLICY = "2.25." + str(uuid.UUID("6b1f4c2e-9a57-4d1b-8e3c-5f0a2d7b9c41").int)
OID_SHA256 = "2.16.840.1.101.3.4.2.1"
OID_ECDSA_SHA256 = "1.2.840.10045.4.3.2"
OID_SIGNED_DATA = "1.2.840.113549.1.7.2"
OID_TST_INFO = "1.2.840.113549.1.9.16.1.4"
OID_CONTENT_TYPE = "1.2.840.113549.1.9.3"
OID_MESSAGE_DIGEST = "1.2.840.113549.1.9.4"
OID_SIGNING_CERT_V2 = "1.2.840.113549.1.9.16.2.47"


class TokenError(ValueError):
    """A time-stamp token that doesn't verify; the message says why."""


# ---- DER ---------------------------------------------------------------------------------------------


def _length(n: int) -> bytes:
    if n < 0x80:
        return bytes([n])
    b = n.to_bytes((n.bit_length() + 7) // 8, "big")
    return bytes([0x80 | len(b)]) + b


def tlv(tag: int, body: bytes) -> bytes:
    return bytes([tag]) + _length(len(body)) + body


def seq(*items: bytes) -> bytes:
    return tlv(0x30, b"".join(items))


def set_of(*items: bytes) -> bytes:
    return tlv(0x31, b"".join(sorted(items)))  # DER: a SET OF's members in order of their encodings


def integer(n: int) -> bytes:
    return tlv(0x02, n.to_bytes(n.bit_length() // 8 + 1, "big", signed=True))


def octets(b: bytes) -> bytes:
    return tlv(0x04, b)


def oid(dotted: str) -> bytes:
    parts = [int(p) for p in dotted.split(".")]
    out = bytearray()
    for n in [40 * parts[0] + parts[1], *parts[2:]]:
        chunk = [n & 0x7F]
        while n > 0x7F:
            n >>= 7
            chunk.append(0x80 | (n & 0x7F))
        out += bytes(reversed(chunk))
    return tlv(0x06, bytes(out))


def gentime(at: datetime) -> bytes:
    at = at.astimezone(UTC)
    frac = f"{at.microsecond:06d}".rstrip("0")
    return tlv(0x18, (at.strftime("%Y%m%d%H%M%S") + ("." + frac if frac else "") + "Z").encode())


def parse(b: bytes, i: int = 0) -> tuple[int, bytes, int]:
    """(tag, contents, index after) of the DER element at [i]. Single-byte tags, definite lengths only."""
    if i + 2 > len(b):
        raise TokenError("truncated DER")
    tag, n, i = b[i], b[i + 1], i + 2
    if n & 0x80:
        k = n & 0x7F
        if k == 0 or k > 4 or i + k > len(b):
            raise TokenError("bad DER length")
        n, i = int.from_bytes(b[i:i + k], "big"), i + k
    if i + n > len(b):
        raise TokenError("truncated DER")
    return tag, b[i:i + n], i + n


def items(body: bytes) -> list[tuple[int, bytes, bytes]]:
    """The elements inside a constructed value: (tag, contents, whole encoding)."""
    out, i = [], 0
    while i < len(body):
        tag, val, j = parse(body, i)
        out.append((tag, val, body[i:j]))
        i = j
    return out


def oid_str(contents: bytes) -> str:
    nums, n = [], 0
    for c in contents:
        n = (n << 7) | (c & 0x7F)
        if not c & 0x80:
            nums.append(n)
            n = 0
    first = min(nums[0] // 40, 2)
    return ".".join(map(str, [first, nums[0] - 40 * first, *nums[1:]]))


def _expect(el: tuple[int, bytes, bytes], tag: int, what: str) -> bytes:
    if el[0] != tag:
        raise TokenError(f"{what}: expected tag {tag:#x}, got {el[0]:#x}")
    return el[1]


# ---- the authority -----------------------------------------------------------------------------------


@dataclass(frozen=True)
class TimeStampAuthority:
    key: ec.EllipticCurvePrivateKey
    cert: x509.Certificate

    @property
    def cert_der(self) -> bytes:
        return self.cert.public_bytes(serialization.Encoding.DER)

    @property
    def cert_pem(self) -> str:
        return self.cert.public_bytes(serialization.Encoding.PEM).decode()

    def stamp(self, digest: bytes, at: datetime | None = None, serial: int | None = None) -> bytes:
        """A TimeStampToken over the sha-256 [digest] (32 bytes)."""
        if len(digest) != 32:
            raise ValueError("a sha-256 digest is 32 bytes")
        at = at or datetime.now(UTC)
        serial = serial if serial is not None else secrets.randbits(127)
        sha256 = seq(oid(OID_SHA256))
        tst_info = seq(integer(1), oid(POLICY), seq(sha256, octets(digest)), integer(serial), gentime(at),
                       seq(integer(1)))   # accuracy: one second
        cert_der = self.cert_der
        attrs = [
            seq(oid(OID_CONTENT_TYPE), set_of(oid(OID_TST_INFO))),
            seq(oid(OID_MESSAGE_DIGEST), set_of(octets(hashlib.sha256(tst_info).digest()))),
            seq(oid(OID_SIGNING_CERT_V2), set_of(seq(seq(seq(octets(hashlib.sha256(cert_der).digest())))))),
        ]
        signed = set_of(*attrs)   # the signature is over the SET OF encoding (RFC 5652 §5.4)
        sig = self.key.sign(signed, ec.ECDSA(hashes.SHA256()))
        signer = seq(integer(1), seq(self.cert.issuer.public_bytes(), integer(self.cert.serial_number)), sha256,
                     tlv(0xA0, parse(signed)[1]), seq(oid(OID_ECDSA_SHA256)),
                     octets(sig))
        signed_data = seq(integer(3), set_of(sha256), seq(oid(OID_TST_INFO), tlv(0xA0, octets(tst_info))),
                          tlv(0xA0, cert_der), set_of(signer))
        return seq(oid(OID_SIGNED_DATA), tlv(0xA0, signed_data))


def generate(common_name: str = "Birdseye local TSA", days: int = 3650) -> TimeStampAuthority:
    """A new key and self-signed TSA certificate (critical EKU timeStamping only, RFC 3161 §2.3)."""
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, common_name)])
    now = datetime.now(UTC)
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(now - timedelta(minutes=5)).not_valid_after(now + timedelta(days=days))
            .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.TIME_STAMPING]), critical=True)
            .add_extension(x509.KeyUsage(digital_signature=True, content_commitment=True, key_encipherment=False,
                                         data_encipherment=False, key_agreement=False, key_cert_sign=False,
                                         crl_sign=False, encipher_only=False, decipher_only=False), critical=True)
            .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
            .sign(key, hashes.SHA256()))
    return TimeStampAuthority(key, cert)


def save(tsa: TimeStampAuthority, directory: str | os.PathLike) -> tuple[Path, Path]:
    """Writes `tsa.key` (mode 0600) and `tsa.pem` into [directory]; refuses to overwrite a key."""
    d = Path(directory)
    d.mkdir(parents=True, exist_ok=True)
    key_path, cert_path = d / "tsa.key", d / "tsa.pem"
    if key_path.exists():
        raise FileExistsError(f"{key_path} exists: a TSA key is never replaced in place")
    fd = os.open(key_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "wb") as f:
        f.write(tsa.key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                      serialization.NoEncryption()))
    cert_path.write_text(tsa.cert_pem)
    return key_path, cert_path


def load(key_file: str, cert_file: str) -> TimeStampAuthority:
    key = serialization.load_pem_private_key(Path(key_file).read_bytes(), password=None)
    cert = x509.load_pem_x509_certificate(Path(cert_file).read_bytes())
    if not isinstance(key, ec.EllipticCurvePrivateKey) or key.curve.name != "secp256r1":
        raise ValueError("the TSA key must be P-256")
    if key.public_key().public_numbers() != cert.public_key().public_numbers():
        raise ValueError("the TSA certificate is not for the TSA key")
    return TimeStampAuthority(key, cert)


def from_settings(settings) -> TimeStampAuthority | None:
    """The configured TSA, or None (checkpoints are then made without a time-stamp, and say so)."""
    key_file, cert_file = getattr(settings, "tsa_key_file", None), getattr(settings, "tsa_cert_file", None)
    if not key_file or not cert_file:
        return None
    return load(key_file, cert_file)


def cert_from_settings(settings) -> x509.Certificate | None:
    """Only the TSA certificate (the API publishes it; it never needs the key)."""
    cert_file = getattr(settings, "tsa_cert_file", None)
    return x509.load_pem_x509_certificate(Path(cert_file).read_bytes()) if cert_file else None


# ---- verification ------------------------------------------------------------------------------------


def verify(token: bytes, digest: bytes, cert_der: bytes) -> datetime:
    """The token's genTime if [token] is a time-stamp over [digest] signed by the key of [cert_der];
    TokenError otherwise. Checks the signed attributes, the certificate hash and the EKU."""
    ci = items(_expect(items(token)[0], 0x30, "ContentInfo"))
    if oid_str(_expect(ci[0], 0x06, "contentType")) != OID_SIGNED_DATA:
        raise TokenError("not CMS SignedData")
    sd = items(_expect(items(_expect(ci[1], 0xA0, "content"))[0], 0x30, "SignedData"))
    encap = items(_expect(sd[2], 0x30, "encapContentInfo"))
    if oid_str(_expect(encap[0], 0x06, "eContentType")) != OID_TST_INFO:
        raise TokenError("the content is not a TSTInfo")
    tst_der = _expect(items(_expect(encap[1], 0xA0, "eContent"))[0], 0x04, "eContent")
    signers = items(_expect(sd[-1], 0x31, "signerInfos"))
    if len(signers) != 1:
        raise TokenError("exactly one signer expected")
    si = items(_expect(signers[0], 0x30, "SignerInfo"))
    attrs_el = next((e for e in si if e[0] == 0xA0), None)
    if attrs_el is None:
        raise TokenError("no signed attributes")
    got: dict[str, bytes] = {}
    for a in items(attrs_el[1]):
        a_oid, a_vals = items(_expect(a, 0x30, "Attribute"))
        got[oid_str(a_oid[1])] = items(_expect(a_vals, 0x31, "values"))[0][1]
    if OID_CONTENT_TYPE not in got or oid_str(got[OID_CONTENT_TYPE]) != OID_TST_INFO:
        raise TokenError("the contentType attribute is not TSTInfo")
    if got.get(OID_MESSAGE_DIGEST) != hashlib.sha256(tst_der).digest():
        raise TokenError("the messageDigest attribute doesn't match the TSTInfo")
    if OID_SIGNING_CERT_V2 not in got:
        raise TokenError("no signingCertificateV2 attribute")
    ess = items(items(items(got[OID_SIGNING_CERT_V2])[0][1])[0][1])
    if _expect(ess[-1] if ess[0][0] == 0x30 else ess[0], 0x04, "certHash") != hashlib.sha256(cert_der).digest():
        raise TokenError("the token names another certificate")
    sig = _expect(si[-1], 0x04, "signature")
    cert = x509.load_der_x509_certificate(cert_der)
    try:
        eku = cert.extensions.get_extension_for_class(x509.ExtendedKeyUsage)
    except x509.ExtensionNotFound as e:
        raise TokenError("the certificate has no extended key usage") from e
    if not eku.critical or list(eku.value) != [ExtendedKeyUsageOID.TIME_STAMPING]:
        raise TokenError("the certificate is not a TSA certificate (critical EKU timeStamping only)")
    pub = cert.public_key()
    if not isinstance(pub, ec.EllipticCurvePublicKey):
        raise TokenError("the certificate's key is not EC")
    try:
        pub.verify(sig, b"\x31" + attrs_el[2][1:], ec.ECDSA(hashes.SHA256()))
    except InvalidSignature as e:
        raise TokenError("the signature does not verify") from e
    tst = items(_expect(items(tst_der)[0], 0x30, "TSTInfo"))
    imprint = items(_expect(tst[2], 0x30, "messageImprint"))
    if oid_str(items(imprint[0][1])[0][1]) != OID_SHA256:
        raise TokenError("the imprint is not sha-256")
    if _expect(imprint[1], 0x04, "hashedMessage") != digest:
        raise TokenError("the token is over another digest")
    return gen_time(_expect(tst[4], 0x18, "genTime"))


def gen_time(contents: bytes) -> datetime:
    s = contents.decode()
    if not s.endswith("Z"):
        raise TokenError("genTime must be UTC")
    main, _, frac = s[:-1].partition(".")
    at = datetime.strptime(main, "%Y%m%d%H%M%S").replace(tzinfo=UTC)
    return at.replace(microsecond=int((frac + "000000")[:6])) if frac else at
