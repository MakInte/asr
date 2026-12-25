"""T5.8: the server opens what a hardened phone sends, held to the vector the phone made."""

from __future__ import annotations

import base64
import hashlib
import json
from pathlib import Path

import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec

from fieldvoice_api.hardened import DecryptError, StreamingKey, decrypt_fve1, file_aad, info, open_, seal

VECTOR = json.loads((Path(__file__).resolve().parents[3] / "schemas/fixtures/hardened/session.json").read_text())
SID = VECTOR["session_id"]


def b64u(s: str) -> bytes:
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def org_key() -> ec.EllipticCurvePrivateKey:
    return serialization.load_der_private_key(base64.b64decode(VECTOR["upload_key"]["private_pkcs8"]), None)


def test_the_phones_wrapped_key_opens_to_its_keyset():
    assert open_(org_key(), b64u(VECTOR["enc"]["wrapped_dek"]), info(SID)) == base64.b64decode(VECTOR["keyset"])


def test_the_phones_files_decrypt_to_their_plaintext_hash():
    key = StreamingKey.from_keyset(base64.b64decode(VECTOR["keyset"]))
    assert (key.segment_size, key.derived_key_size) == (65536, 32)
    for f in VECTOR["files"]:
        plain = decrypt_fve1(key, base64.b64decode(f["fve1"]), file_aad(SID, f["file"]))
        assert len(plain) == f["bytes"] and hashlib.sha256(plain).hexdigest() == f["sha256"]
        assert plain.startswith(b"fLaC")


def test_wrong_key_info_or_tampering_fails():
    wrapped = b64u(VECTOR["enc"]["wrapped_dek"])
    with pytest.raises(DecryptError):
        open_(ec.generate_private_key(ec.SECP256R1()), wrapped, info(SID))
    with pytest.raises(DecryptError):
        open_(org_key(), wrapped, info("01JF0000000000000000000000"))
    key = StreamingKey.from_keyset(base64.b64decode(VECTOR["keyset"]))
    f = VECTOR["files"][1]
    data = bytearray(base64.b64decode(f["fve1"]))
    with pytest.raises(DecryptError):
        decrypt_fve1(key, bytes(data), file_aad(SID, "audio/0001.flac"))  # another file's AAD
    data[5000] ^= 1
    with pytest.raises(DecryptError):
        decrypt_fve1(key, bytes(data), file_aad(SID, f["file"]))
    with pytest.raises(DecryptError):
        decrypt_fve1(key, base64.b64decode(f["fve1"])[:-100], file_aad(SID, f["file"]))  # cut short


def test_python_seal_opens_with_python_open():
    k = ec.generate_private_key(ec.SECP256R1())
    assert open_(k, seal(k.public_key(), b"keyset", b"i"), b"i") == b"keyset"
