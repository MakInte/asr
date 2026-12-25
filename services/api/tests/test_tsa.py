"""The local RFC 3161 time-stamp authority (tsa.py, plan 5.4)."""

from __future__ import annotations

import hashlib
import os
import shutil
import subprocess
from datetime import UTC, datetime

import pytest

from fieldvoice_api import admin, tsa


@pytest.fixture(scope="module")
def authority():
    return tsa.generate()


def test_a_token_verifies_over_its_digest_only(authority):
    digest = hashlib.sha256(b"checkpoint").digest()
    at = datetime(2026, 12, 19, 12, 0, 0, 250000, tzinfo=UTC)
    token = authority.stamp(digest, at=at, serial=7)
    assert tsa.verify(token, digest, authority.cert_der) == at
    with pytest.raises(tsa.TokenError, match="another digest"):
        tsa.verify(token, hashlib.sha256(b"other").digest(), authority.cert_der)
    with pytest.raises(tsa.TokenError, match="another certificate"):
        tsa.verify(token, digest, tsa.generate().cert_der)
    # One flipped byte in the signed TSTInfo: its digest no longer matches the signed attribute.
    i = token.index(digest)
    forged = token[:i] + bytes([token[i] ^ 1]) + token[i + 1:]
    with pytest.raises(tsa.TokenError, match="messageDigest"):
        tsa.verify(forged, bytes([digest[0] ^ 1]) + digest[1:], authority.cert_der)
    with pytest.raises(ValueError):
        authority.stamp(b"short")


def test_the_der_helpers_round_trip():
    assert tsa.oid_str(tsa.parse(tsa.oid(tsa.POLICY))[1]) == tsa.POLICY
    assert tsa.oid_str(tsa.parse(tsa.oid("1.2.840.113549.1.9.16.1.4"))[1]) == "1.2.840.113549.1.9.16.1.4"
    for n in (0, 1, 127, 128, 255, 256, 2**127 - 1):
        tag, body, _ = tsa.parse(tsa.integer(n))
        assert tag == 2 and int.from_bytes(body, "big", signed=True) == n
    long = tsa.octets(b"x" * 300)
    assert tsa.parse(long)[1] == b"x" * 300 and long[1] == 0x82
    with pytest.raises(tsa.TokenError):
        tsa.parse(long[:-1])


def openssl() -> str | None:
    # LibreSSL (macOS /usr/bin) won't take a self-signed TSA certificate as its own trust anchor.
    for path in ("/opt/homebrew/bin/openssl", "/opt/homebrew/opt/openssl@3/bin/openssl", shutil.which("openssl")):
        if path and os.path.exists(path) and "OpenSSL" in subprocess.run([path, "version"], capture_output=True, text=True).stdout:
            return path
    return None


@pytest.mark.skipif(openssl() is None, reason="needs OpenSSL (not LibreSSL)")
def test_openssl_accepts_the_token(authority, tmp_path):
    digest = hashlib.sha256(b"anchor").digest()
    (tmp_path / "t.der").write_bytes(authority.stamp(digest))
    (tmp_path / "tsa.pem").write_text(authority.cert_pem)

    def check(d: bytes):
        return subprocess.run([openssl(), "ts", "-verify", "-digest", d.hex(), "-in", str(tmp_path / "t.der"),
                               "-token_in", "-CAfile", str(tmp_path / "tsa.pem")], capture_output=True, text=True)
    ok = check(digest)
    assert ok.returncode == 0 and "Verification: OK" in ok.stdout, ok.stderr
    assert check(hashlib.sha256(b"other").digest()).returncode != 0


def test_tsa_init_writes_a_private_key_once(tmp_path, capsys):
    assert admin.main(["tsa-init", str(tmp_path / "tsa")]) in (0, None)
    out = capsys.readouterr().out
    assert f"FV_TSA_KEY_FILE={tmp_path / 'tsa' / 'tsa.key'}" in out
    assert (tmp_path / "tsa" / "tsa.key").stat().st_mode & 0o777 == 0o600
    loaded = tsa.load(str(tmp_path / "tsa" / "tsa.key"), str(tmp_path / "tsa" / "tsa.pem"))
    digest = hashlib.sha256(b"x").digest()
    tsa.verify(loaded.stamp(digest), digest, loaded.cert_der)
    with pytest.raises(FileExistsError):
        tsa.save(tsa.generate(), tmp_path / "tsa")
    (tmp_path / "other.pem").write_text(tsa.generate().cert_pem)
    with pytest.raises(ValueError, match="not for the TSA key"):
        tsa.load(str(tmp_path / "tsa" / "tsa.key"), str(tmp_path / "other.pem"))
