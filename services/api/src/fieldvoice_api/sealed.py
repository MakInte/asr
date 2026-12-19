"""Content encryption at rest (plan 3.4): photos (and later other evidence files) are AES-256-GCM
encrypted by the api before they reach the object store, so the store's disks and backups hold only
ciphertext.

Each org's key is HKDF-SHA256 of `FV_CONTENT_KEY_SECRET` with the org id and a key version, like the
receipt keys (signing.py). A stored object is `FVC1 || version (4 bytes) || nonce (12) || ciphertext`;
the object key is the associated data, so a blob moved to another key doesn't open.
"""

from __future__ import annotations

import os
import struct

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

MAGIC = b"FVC1"
VERSION = 1   # the key version new objects use


class SealError(ValueError):
    """A blob that isn't ours or doesn't open."""


def org_key(secret: str, org_id: str, version: int) -> bytes:
    return HKDF(algorithm=hashes.SHA256(), length=32, salt=b"fieldvoice content v1",
                info=f"{org_id}:{version}".encode()).derive(secret.encode())


def seal(secret: str, org_id: str, object_key: str, data: bytes, version: int = VERSION) -> bytes:
    nonce = os.urandom(12)
    ct = AESGCM(org_key(secret, org_id, version)).encrypt(nonce, data, object_key.encode())
    return MAGIC + struct.pack(">I", version) + nonce + ct


def unseal(secret: str, org_id: str, object_key: str, blob: bytes) -> bytes:
    if len(blob) < 4 + 4 + 12 + 16 or blob[:4] != MAGIC:
        raise SealError("not a sealed object")
    (version,) = struct.unpack(">I", blob[4:8])
    try:
        return AESGCM(org_key(secret, org_id, version)).decrypt(blob[8:20], blob[20:], object_key.encode())
    except InvalidTag as e:
        raise SealError("the object doesn't open with this org's key") from e
