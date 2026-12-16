"""T5.8: hardened sessions upload as ciphertext; the receipt comes only after a test decrypt (10 §4.10, 12 R3)."""

from __future__ import annotations

import base64
import hashlib
import json
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from fieldvoice_api import admin
from fieldvoice_api.auth import StaticKeySource
from fieldvoice_api.dpop import b64u
from fieldvoice_api.hardened import StreamingKey, encrypt_fve1, file_aad, info, seal
from fieldvoice_api.main import create_app
from fieldvoice_api.signing import public_key_of
from fieldvoice_api.unwrap import KeyDirUnwrapper, UnwrapUnavailable, create_unwrap_app

from .conftest import Caller, events_ndjson, flac, jwks, make_settings, manifest, receipt_payload
from .test_api import conforms, finalize, open_session, put_chunk, put_events

FVE1 = "application/vnd.fieldvoice.fve1"
VECTOR = json.loads((Path(__file__).resolve().parents[3] / "schemas/fixtures/hardened/session.json").read_text())
KEYSET = base64.b64decode(VECTOR["keyset"])  # any Tink streaming keyset; the phone's own, here
KEY = StreamingKey.from_keyset(KEYSET)


@pytest.fixture(scope="module")
def unwrapper(pg, tmp_path_factory):
    """Org A's newest upload key, its private half only in the unwrap service's key directory."""
    u = KeyDirUnwrapper(tmp_path_factory.mktemp("unwrap-keys"))
    made = u.keygen()
    admin.add_upload_key("org-a", json.dumps(made), url=pg["migrate"])
    u.made = made
    return u


@pytest.fixture(scope="module")
def hclient(pg, store, pushes, unwrapper):
    app = create_app(make_settings(pg), store=store, keys=StaticKeySource(jwks()), push=pushes, unwrapper=unwrapper)
    with TestClient(app) as c:
        yield c


@pytest.fixture
def phone(hclient):
    return Caller(hclient)


def enc_block(sid: str, recipient: dict, keyset: bytes = KEYSET) -> dict:
    wrapped = seal(public_key_of(recipient["jwk"]), keyset, info(sid))
    return {"alg": "HPKE-Base-P256-SHA256-AES256GCM", "kid": recipient["kid"], "wrapped_dek": b64u(wrapped),
            "dek_format": "tink-keyset", "file_format": "fve1"}


def hardened_session(c: Caller, n: int = 2):
    """Opens a session; returns (sid, plaintext chunks, their FVE1 files, the sealed manifest with enc)."""
    device = c.enrol()
    assert c.upload_key is not None and c.upload_key["kid"]
    sid, opened, r = open_session(c, device=device)
    assert r.status_code == 201, r.text
    plain = [flac(f"hardened-{i}") * 40 for i in range(1, n + 1)]
    m = manifest(opened, plain, events_ndjson())
    m["enc"] = enc_block(sid, c.upload_key)
    files = [encrypt_fve1(KEY, p, file_aad(sid, f"audio/{i:04d}.flac"), record_bytes=1000)
             for i, p in enumerate(plain, start=1)]
    return sid, plain, files, m


def put_fve1(c: Caller, sid: str, seq: int, data: bytes):
    return put_chunk(c, sid, seq, data, headers={"Content-Type": FVE1})


def test_hardened_session_completes_after_a_test_decrypt(phone, store):
    sid, plain, files, m = hardened_session(phone)
    for seq, f in enumerate(files, start=1):
        r = put_fve1(phone, sid, seq, f)
        assert r.status_code == 201, r.text
        conforms(r.json(), "ChunkReceipt")
        assert r.json()["encrypted"] is True and r.json()["sha256"] == hashlib.sha256(f).hexdigest()
    assert put_fve1(phone, sid, 1, files[0]).json() | {"received_at": None} == {
        "status": "duplicate", "seq": 1, "sha256": hashlib.sha256(files[0]).hexdigest(), "received_at": None,
        "encrypted": True}
    [key] = [k for k in store.objects if f"/s/{sid}/audio/00001-" in k]
    assert key.endswith(".fve1") and store.objects[key] == files[0]  # stored as sent: ciphertext
    assert put_events(phone, sid, 1, events_ndjson()).status_code == 201

    r = finalize(phone, sid, m)
    assert r.status_code == 200, r.text
    assert r.json()["session"]["state"] == "queued"
    got = receipt_payload(r.json()["receipt"], phone.receipt_key)
    # The receipt names the plaintext digests the signed manifest lists, which the test decrypt proved.
    assert got["chunks"] == [{"seq": i, "sha256": hashlib.sha256(p).hexdigest()} for i, p in enumerate(plain, 1)]


def test_finalize_first_then_encrypted_chunks(phone):
    sid, plain, files, m = hardened_session(phone)
    assert put_events(phone, sid, 1, events_ndjson()).status_code == 201
    r = finalize(phone, sid, m)
    assert r.status_code == 202 and r.json()["session"]["state"] == "receiving", r.text
    assert put_fve1(phone, sid, 1, files[0]).status_code == 201
    r = put_fve1(phone, sid, 2, files[1])
    assert r.status_code == 201, r.text
    again = finalize(phone, sid, m)
    assert again.json()["session"]["state"] == "queued" and again.json()["receipt"]


def test_a_wrong_wrapped_key_gets_no_receipt(phone):
    sid, _, files, m = hardened_session(phone)
    m["enc"]["wrapped_dek"] = b64u(seal(public_key_of(VECTOR["upload_key"]["jwk"]), KEYSET, info(sid)))
    for seq, f in enumerate(files, start=1):
        assert put_fve1(phone, sid, seq, f).status_code == 201
    assert put_events(phone, sid, 1, events_ndjson()).status_code == 201
    r = finalize(phone, sid, m)
    assert (r.status_code, r.json()["code"]) == (422, "decrypt_failed"), r.text
    state = phone.client.get(f"/api/v1/sessions/{sid}", headers=phone.read).json()["state"]
    assert state == "receiving"  # rolled back: the phone keeps its package and may try again

    m["enc"] = enc_block(sid, phone.upload_key)  # a key sealed for another session's info fails too
    m["enc"]["wrapped_dek"] = b64u(seal(public_key_of(phone.upload_key["jwk"]), KEYSET, info("0" * 26)))
    assert finalize(phone, sid, m).json()["code"] == "decrypt_failed"

    m["enc"] = enc_block(sid, phone.upload_key)
    assert finalize(phone, sid, m).json()["session"]["state"] == "queued"


def test_ciphertext_that_doesnt_match_the_plaintext_hash(phone):
    sid, plain, files, m = hardened_session(phone)
    # Chunk 2 is a valid FVE1 file under the Session key, but of other audio than the manifest lists.
    forged = encrypt_fve1(KEY, flac("not what was recorded") * 40, file_aad(sid, "audio/0002.flac"))
    assert put_fve1(phone, sid, 1, files[0]).status_code == 201
    assert put_fve1(phone, sid, 2, forged).status_code == 201
    assert put_events(phone, sid, 1, events_ndjson()).status_code == 201
    r = finalize(phone, sid, m)
    assert (r.status_code, r.json()["code"]) == (422, "chunk_plaintext_mismatch"), r.text

    # Chunk 1's file under chunk 2's slot: authenticated for another path, so it doesn't decrypt at all.
    # Only the phone holds the Session key, so that chunk isn't the phone's: dropped and asked for again.
    sid, plain, files, m = hardened_session(phone)
    assert put_fve1(phone, sid, 1, files[0]).status_code == 201
    assert put_fve1(phone, sid, 2, files[0]).status_code == 201
    assert put_events(phone, sid, 1, events_ndjson()).status_code == 201
    r = finalize(phone, sid, m)
    assert (r.status_code, r.json()["session"]["missing"]) == (202, [2]), r.text
    assert put_fve1(phone, sid, 2, files[1]).status_code == 201
    assert finalize(phone, sid, m).json()["session"]["state"] == "queued"

    # When no chunk opens, the key is what's wrong: nothing is dropped.
    sid, plain, files, m = hardened_session(phone)
    assert put_fve1(phone, sid, 1, files[1]).status_code == 201  # each file under the other's path
    assert put_fve1(phone, sid, 2, files[0]).status_code == 201
    assert put_events(phone, sid, 1, events_ndjson()).status_code == 201
    assert finalize(phone, sid, m).json()["code"] == "decrypt_failed"
    assert phone.client.get(f"/api/v1/sessions/{sid}", headers=phone.read).json()["chunks_received"] == 2

    # Encrypted, but not a FLAC stream inside.
    sid, plain, files, m = hardened_session(phone, n=1)
    noise = b"RIFF" + b"x" * 500
    m["audio"]["chunks"][0].update(bytes=len(noise), sha256=hashlib.sha256(noise).hexdigest())
    assert put_fve1(phone, sid, 1, encrypt_fve1(KEY, noise, file_aad(sid, "audio/0001.flac"))).status_code == 201
    assert put_events(phone, sid, 1, events_ndjson()).status_code == 201
    assert finalize(phone, sid, m).json()["code"] == "chunk_plaintext_mismatch"


def test_a_session_is_all_encrypted_or_all_plaintext(phone, store):
    """12 R3: one session, one mode. The signed manifest decides which: before it arrives either mode is
    taken (refusing the second would let whoever uploads first block the session, contract §4); finalize
    then drops every chunk in the other mode and asks for it again."""
    sid, plain, files, m = hardened_session(phone)
    assert put_fve1(phone, sid, 1, files[0]).status_code == 201
    assert put_chunk(phone, sid, 2, plain[1]).status_code == 201  # plaintext next to an encrypted chunk
    assert put_events(phone, sid, 1, events_ndjson()).status_code == 201
    r = finalize(phone, sid, m)
    assert (r.status_code, r.json()["session"]["missing"]) == (202, [2]), r.text
    assert not any(f"/s/{sid}/audio/00002-" in k for k in store.objects)  # no plaintext kept beside it
    assert put_fve1(phone, sid, 2, files[1]).status_code == 201
    assert finalize(phone, sid, m).json()["session"]["state"] == "queued"

    # A baseline manifest (no enc) drops an encrypted chunk the same way, and takes none after.
    sid, plain, files, m = hardened_session(phone)
    del m["enc"]
    assert put_fve1(phone, sid, 1, files[0]).status_code == 201
    r = finalize(phone, sid, m)
    assert (r.status_code, r.json()["session"]["missing"]) == (202, [1, 2]), r.text
    assert put_fve1(phone, sid, 1, files[0]).json()["code"] == "session_conflict"
    assert put_chunk(phone, sid, 1, plain[0]).status_code == 201  # plaintext is what it expects


def test_fve1_body_and_enc_kid_are_checked(phone):
    sid, plain, files, m = hardened_session(phone)
    r = put_fve1(phone, sid, 1, plain[0])  # FLAC bytes sent as FVE1
    assert (r.status_code, r.json()["code"]) == (415, "unsupported_media_type")
    r = put_chunk(phone, sid, 1, files[0], headers={"Content-Type": FVE1}, digest_of=plain[0])
    assert (r.status_code, r.json()["code"]) == (422, "digest_mismatch")  # Repr-Digest is over the ciphertext

    m["enc"]["kid"] = VECTOR["upload_key"]["kid"]  # not one of org A's upload keys
    r = finalize(phone, sid, m)
    assert (r.status_code, r.json()["code"]) == (422, "schema_invalid_fields"), r.text


def test_without_an_unwrapper_encrypted_chunks_wait(client, phone):
    sid, plain, files, m = hardened_session(phone)
    r = put_fve1(phone, sid, 1, files[0])
    assert r.status_code == 201
    plain_api = Caller(client)
    plain_api.upload, plain_api.read, plain_api.key = phone.upload, phone.read, phone.key
    r = put_chunk(plain_api, sid, 2, files[1], headers={"Content-Type": FVE1})
    assert (r.status_code, r.json()["code"]) == (503, "hardened_unavailable")


class FlakyUnwrapper:
    async def unwrap(self, kid, wrapped, inf):
        raise UnwrapUnavailable("the unwrap service is down")


def test_an_unreachable_unwrap_service_is_503_and_keeps_the_session_open(pg, store, pushes, phone):
    sid, plain, files, m = hardened_session(phone)
    for seq, f in enumerate(files, start=1):
        assert put_fve1(phone, sid, seq, f).status_code == 201
    assert put_events(phone, sid, 1, events_ndjson()).status_code == 201
    app = create_app(make_settings(pg), store=store, keys=StaticKeySource(jwks()), push=pushes,
                     unwrapper=FlakyUnwrapper())
    with TestClient(app) as down:
        r = down.post(f"/api/v1/sessions/{sid}/finalize", headers=phone.upload,
                      json={"manifest": m, "manifest_jws": phone.sign(m), "events_parts": 1})
        assert (r.status_code, r.json()["code"]) == (503, "hardened_unavailable"), r.text
    assert finalize(phone, sid, m).json()["session"]["state"] == "queued"  # retried once it's back


# ---- the unwrap service itself ---------------------------------------------------------------------

def test_unwrap_service(tmp_path):
    keys = KeyDirUnwrapper(tmp_path)
    made = keys.keygen()
    assert oct((tmp_path / f"{made['kid']}.pem").stat().st_mode & 0o777) == "0o600"
    sid = "01JF0000000000000000000058"
    wrapped = seal(public_key_of(made["jwk"]), KEYSET, info(sid))
    with TestClient(create_unwrap_app(tmp_path, "s3cret")) as svc:
        body = {"kid": made["kid"], "wrapped_dek": b64u(wrapped), "info": b64u(info(sid))}
        assert svc.post("/unwrap", json=body).status_code == 401
        assert svc.post("/unwrap", json=body, headers={"Authorization": "Bearer nope"}).status_code == 401
        auth = {"Authorization": "Bearer s3cret"}
        r = svc.post("/unwrap", json=body, headers=auth)
        assert r.status_code == 200 and base64.b64decode(r.json()["keyset"]) == KEYSET
        assert svc.post("/unwrap", json={**body, "info": b64u(info("0" * 26))}, headers=auth).status_code == 422
        assert svc.post("/unwrap", json={**body, "kid": VECTOR["upload_key"]["kid"]}, headers=auth).status_code == 404


def test_the_apis_unwrap_client_maps_the_services_answers(tmp_path):
    import asyncio

    from fieldvoice_api.hardened import DecryptError
    from fieldvoice_api.unwrap import HttpUnwrapper, UnknownKey

    keys = KeyDirUnwrapper(tmp_path)
    made = keys.keygen()
    sid = "01JF0000000000000000000058"
    wrapped = seal(public_key_of(made["jwk"]), KEYSET, info(sid))
    svc = TestClient(create_unwrap_app(tmp_path, "s3cret"))

    class InProcess(HttpUnwrapper):
        def _call(self, body: bytes):
            r = svc.post("/unwrap", content=body, headers={"Authorization": f"Bearer {self.token}"})
            return r.status_code, r.json()

    ok = InProcess("http://unwrap:8100", "s3cret")
    assert asyncio.run(ok.unwrap(made["kid"], wrapped, info(sid))) == KEYSET
    with pytest.raises(UnknownKey):
        asyncio.run(ok.unwrap(VECTOR["upload_key"]["kid"], wrapped, info(sid)))
    with pytest.raises(DecryptError):
        asyncio.run(ok.unwrap(made["kid"], wrapped, info("0" * 26)))
    with pytest.raises(UnwrapUnavailable):  # a wrong token is the server's misconfiguration, not the phone's fault
        asyncio.run(InProcess("http://unwrap:8100", "wrong").unwrap(made["kid"], wrapped, info(sid)))
    with pytest.raises(UnwrapUnavailable):
        asyncio.run(HttpUnwrapper("http://127.0.0.1:1", "s3cret", timeout_s=2).unwrap(made["kid"], wrapped, info(sid)))


def test_the_test_decrypt_runs_with_no_transaction_or_lock_held(phone, unwrapper, pg, monkeypatch):
    """It calls the unwrap service and reads every chunk: no session row lock (nor an open transaction)
    may wait on that."""
    import psycopg

    sid, plain, files, m = hardened_session(phone)
    for seq, f in enumerate(files, start=1):
        assert put_fve1(phone, sid, seq, f).status_code == 201
    assert put_events(phone, sid, 1, events_ndjson()).status_code == 201
    seen = []
    real = unwrapper.unwrap

    async def unwrap(*a, **kw):
        with psycopg.connect(pg["super"], autocommit=True) as conn:
            conn.execute("SET lock_timeout = '1s'")
            conn.execute("SELECT 1 FROM app.session WHERE id = %s FOR UPDATE NOWAIT", (sid,))  # not locked
            seen.append(conn.execute(
                "SELECT count(*) FROM pg_stat_activity WHERE state LIKE 'idle in transaction%%' "
                "AND usename = 'fv_app'").fetchone()[0])
        return await real(*a, **kw)

    monkeypatch.setattr(unwrapper, "unwrap", unwrap)
    r = finalize(phone, sid, m)
    assert r.status_code == 200, r.text
    assert seen == [0]
