"""Hardened mode on the server (plan 13 T5.8, 10 §4.3, 12 R3): opening what an API 35+ phone uploads.

The phone seals each Session's data key, a Tink StreamingAead keyset, with HPKE to the org's upload key
(the manifest's `enc`), and uploads its package files as it stores them: the FVE1 record format of
`StreamingFileCipher`. Three layers, each written out here against its spec with `cryptography`, and held
to a vector the phone made (schemas/fixtures/hardened):

1. **HPKE**, RFC 9180 base mode, DHKEM(P-256, HKDF-SHA256) / HKDF-SHA256 / AES-256-GCM, one message per
   context, no AAD: `enc (65 bytes) || ciphertext`. Only the unwrap service (`unwrap.py`) holds the private
   key; the API asks it to [open].
2. **The Tink keyset** (binary protobuf): the primary key's `AesGcmHkdfStreamingKey`.
3. **FVE1**: `"FVE1" || record*`, record = `u32 BE length || Tink AES-GCM-HKDF streaming ciphertext`, record i
   authenticated with `file AAD || 0x00 || "rec" || u32 BE i`, file AAD `fv1|<session>|<path>`. Record 0 is
   empty. A Tink stream: header `len || salt || 7-byte nonce prefix`, key = HKDF(key_value, salt, AAD),
   segments AES-GCM with nonce `prefix || u32 BE segment || last flag`, the first segment shortened by the
   header.
"""

from __future__ import annotations

import hashlib
import hmac
import os
import struct
from dataclasses import dataclass

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

ALG = "HPKE-Base-P256-SHA256-AES256GCM"
ENC_SIZE = 65
FVE1_MAGIC = b"FVE1"
STREAMING_KEY_URL = "type.googleapis.com/google.crypto.tink.AesGcmHkdfStreamingKey"


class DecryptError(ValueError):
    """Something that should open doesn't: a wrong key, a forged or damaged ciphertext. The message says which."""


def info(session_id: str) -> bytes:
    """The HPKE info a Session's wrapped key is bound to (SessionManifest.Enc.info on the phone)."""
    return f"fv1|dek|session-{session_id}".encode()


# ---- HPKE (RFC 9180) ---------------------------------------------------------------------------

_VERSION = b"HPKE-v1"
_KEM = b"KEM" + struct.pack(">H", 0x0010)
_SUITE = b"HPKE" + struct.pack(">HHH", 0x0010, 0x0001, 0x0002)


def _extract(salt: bytes, ikm: bytes) -> bytes:
    return hmac.new(salt or bytes(32), ikm, hashlib.sha256).digest()


def _expand(prk: bytes, inf: bytes, n: int) -> bytes:
    assert n <= 32
    return hmac.new(prk, inf + b"\x01", hashlib.sha256).digest()[:n]


def _lx(suite: bytes, salt: bytes, label: str, ikm: bytes) -> bytes:
    return _extract(salt, _VERSION + suite + label.encode() + ikm)


def _le(suite: bytes, prk: bytes, label: str, inf: bytes, n: int) -> bytes:
    return _expand(prk, struct.pack(">H", n) + _VERSION + suite + label.encode() + inf, n)


def _point(pub: ec.EllipticCurvePublicKey) -> bytes:
    n = pub.public_numbers()
    return b"\x04" + n.x.to_bytes(32, "big") + n.y.to_bytes(32, "big")


def _schedule(shared: bytes, inf: bytes) -> tuple[bytes, bytes]:
    ctx = b"\x00" + _lx(_SUITE, b"", "psk_id_hash", b"") + _lx(_SUITE, b"", "info_hash", inf)
    secret = _lx(_SUITE, shared, "secret", b"")
    return _le(_SUITE, secret, "key", ctx, 32), _le(_SUITE, secret, "base_nonce", ctx, 12)


def _shared(dh: bytes, enc: bytes, recipient: bytes) -> bytes:
    return _le(_KEM, _lx(_KEM, b"", "eae_prk", dh), "shared_secret", enc + recipient, 32)


def seal(recipient: ec.EllipticCurvePublicKey, plaintext: bytes, inf: bytes) -> bytes:
    """What the phone's Tink HybridEncrypt does (tests, and the dev tools)."""
    eph = ec.generate_private_key(ec.SECP256R1())
    enc = _point(eph.public_key())
    key, nonce = _schedule(_shared(eph.exchange(ec.ECDH(), recipient), enc, _point(recipient)), inf)
    return enc + AESGCM(key).encrypt(nonce, plaintext, None)


def open_(private: ec.EllipticCurvePrivateKey, message: bytes, inf: bytes) -> bytes:
    """Opens an HPKE message sealed to [private]'s public key with [inf]."""
    if len(message) < ENC_SIZE + 16 or message[0] != 4:
        raise DecryptError("not an HPKE P-256 message")
    enc = message[:ENC_SIZE]
    try:
        eph = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), enc)
    except ValueError as e:
        raise DecryptError("the ephemeral key is not a P-256 point") from e
    key, nonce = _schedule(_shared(private.exchange(ec.ECDH(), eph), enc, _point(private.public_key())), inf)
    try:
        return AESGCM(key).decrypt(nonce, message[ENC_SIZE:], None)
    except InvalidTag as e:
        raise DecryptError("the wrapped key doesn't open with this upload key") from e


# ---- the Tink keyset -----------------------------------------------------------------------------


def _fields(buf: bytes) -> list[tuple[int, int | bytes]]:
    """A protobuf message's (field number, value) pairs: varints and length-delimited only."""
    out, i = [], 0

    def varint() -> int:
        nonlocal i
        v = shift = 0
        while True:
            if i >= len(buf) or shift > 63:
                raise DecryptError("truncated protobuf")
            b = buf[i]
            i += 1
            v |= (b & 0x7F) << shift
            shift += 7
            if not b & 0x80:
                return v

    while i < len(buf):
        tag = varint()
        num, wire = tag >> 3, tag & 7
        if wire == 0:
            out.append((num, varint()))
        elif wire == 2:
            n = varint()
            if i + n > len(buf):
                raise DecryptError("truncated protobuf")
            out.append((num, buf[i:i + n]))
            i += n
        else:
            raise DecryptError(f"unexpected protobuf wire type {wire}")
    return out


@dataclass(frozen=True)
class StreamingKey:
    """Tink AesGcmHkdfStreaming parameters and key bytes."""
    key_value: bytes
    segment_size: int
    derived_key_size: int

    @staticmethod
    def from_keyset(keyset: bytes) -> StreamingKey:
        fields = _fields(keyset)
        primary = next((v for n, v in fields if n == 1), None)
        for n, raw in fields:
            if n != 2:
                continue
            key = dict(_fields(raw))
            if key.get(3) != primary or key.get(2) != 1:  # key_id, status ENABLED
                continue
            data = dict(_fields(key[1]))
            if data.get(1) != STREAMING_KEY_URL.encode():
                raise DecryptError(f"not a streaming key: {data.get(1)!r}")
            k = dict(_fields(data[2]))
            params = dict(_fields(k.get(2, b"")))
            if params.get(3, 3) != 3:
                raise DecryptError("only HKDF-SHA256 is supported")
            sk = StreamingKey(bytes(k[3]), int(params[1]), int(params[2]))
            if sk.derived_key_size not in (16, 32) or len(sk.key_value) < sk.derived_key_size:
                raise DecryptError("bad streaming key sizes")
            if not 64 <= sk.segment_size <= 1 << 24:
                raise DecryptError("bad segment size")
            return sk
        raise DecryptError("the keyset has no enabled primary key")

    def decrypt_stream(self, ct: bytes, aad: bytes) -> bytes:
        """One Tink AES-GCM-HKDF streaming ciphertext."""
        header_len = 1 + self.derived_key_size + 7
        if len(ct) < header_len or ct[0] != header_len:
            raise DecryptError("bad stream header")
        salt, prefix = ct[1:1 + self.derived_key_size], ct[1 + self.derived_key_size:header_len]
        key = HKDF(algorithm=hashes.SHA256(), length=self.derived_key_size, salt=salt, info=aad).derive(self.key_value)
        gcm = AESGCM(key)
        body, out, seg, pos = ct[header_len:], [], 0, 0
        first = self.segment_size - header_len
        while True:
            size = first if seg == 0 else self.segment_size
            chunk = body[pos:pos + size]
            last = pos + size >= len(body)
            nonce = prefix + struct.pack(">I", seg) + (b"\x01" if last else b"\x00")
            try:
                out.append(gcm.decrypt(nonce, chunk, None))
            except InvalidTag as e:
                raise DecryptError(f"segment {seg} fails authentication") from e
            if last:
                return b"".join(out)
            pos += size
            seg += 1


def decrypt_fve1(key: StreamingKey, data: bytes, file_aad: bytes) -> bytes:
    """The plaintext of an FVE1 package file. Every record must authenticate, in order."""
    if not data.startswith(FVE1_MAGIC):
        raise DecryptError("not an FVE1 file")
    out, i, pos = [], 0, len(FVE1_MAGIC)
    while pos < len(data):
        if pos + 4 > len(data):
            raise DecryptError("truncated record length")
        (n,) = struct.unpack(">I", data[pos:pos + 4])
        pos += 4
        if n == 0 or pos + n > len(data):
            raise DecryptError(f"record {i} is truncated")
        out.append(key.decrypt_stream(data[pos:pos + n], file_aad + b"\x00rec" + struct.pack(">I", i)))
        pos += n
        i += 1
    if i == 0:
        raise DecryptError("no records")
    return b"".join(out)


def file_aad(session_id: str, path: str) -> bytes:
    return f"fv1|{session_id}|{path}".encode()


def encrypt_stream(key: StreamingKey, plain: bytes, aad: bytes) -> bytes:
    """One Tink AES-GCM-HKDF streaming ciphertext, as the phone writes it (tests and the dev tools)."""
    header_len = 1 + key.derived_key_size + 7
    salt, prefix = os.urandom(key.derived_key_size), os.urandom(7)
    gcm = AESGCM(HKDF(algorithm=hashes.SHA256(), length=key.derived_key_size, salt=salt, info=aad).derive(key.key_value))
    sizes, pos, seg, out = key.segment_size - 16, 0, 0, [bytes([header_len]) + salt + prefix]
    while True:
        size = sizes - header_len if seg == 0 else sizes
        last = pos + size >= len(plain)
        nonce = prefix + struct.pack(">I", seg) + (b"\x01" if last else b"\x00")
        out.append(gcm.encrypt(nonce, plain[pos:pos + size], None))
        if last:
            return b"".join(out)
        pos += size
        seg += 1


def encrypt_fve1(key: StreamingKey, plain: bytes, file_aad: bytes, record_bytes: int = 1 << 16) -> bytes:
    """An FVE1 file: an empty record 0 (as the phone opens one), then [plain] in records of [record_bytes]."""
    parts = [b""] + [plain[i:i + record_bytes] for i in range(0, len(plain), record_bytes)]
    out = [FVE1_MAGIC]
    for i, p in enumerate(parts):
        ct = encrypt_stream(key, p, file_aad + b"\x00rec" + struct.pack(">I", i))
        out.append(struct.pack(">I", len(ct)) + ct)
    return b"".join(out)
