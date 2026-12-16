"""DPoP at the API (plan 13 T5.2; RFC 9449 §4.3, §7, §8, §11.1; 10 §6.3)."""

from __future__ import annotations

import base64
import time
import uuid

import pytest
from fastapi.testclient import TestClient

from fieldvoice_api import admin
from fieldvoice_api.auth import StaticKeySource
from fieldvoice_api.dpop import DpopChecker, Nonces, normalize_uri
from fieldvoice_api.main import create_app

from .conftest import (NONCE_SECRET, Caller, DpopCaller, DpopKey, digest, events_ndjson, flac, jwks, make_settings,
                       manifest, mint, open_body, registration, ulid)

# ---- pure checks (no database) -----------------------------------------------------------------------


class Clock:
    def __init__(self, t: float = 1_800_000_000.0) -> None:
        self.t = t

    def __call__(self) -> float:
        return self.t


def test_nonce_is_accepted_for_its_ttl_then_refused():
    clock = Clock()
    nonces = Nonces(b"k" * 32, ttl=300, clock=clock)
    n = nonces.current()
    assert nonces.valid(n)
    clock.t += 299
    assert nonces.valid(n)
    clock.t += 300
    assert not nonces.valid(n)
    assert nonces.valid(nonces.current())


def test_forged_or_foreign_nonces_are_refused():
    clock = Clock()
    ours, theirs = Nonces(b"a" * 32, 300, clock), Nonces(b"b" * 32, 300, clock)
    assert not ours.valid(theirs.current())
    n = ours.current()
    assert not ours.valid(n[:-2] + ("AA" if not n.endswith("AA") else "BB"))
    for junk in (None, 7, "", "!!!", "x" * 65):
        assert not ours.valid(junk)


def test_htu_normalisation():
    assert normalize_uri("HTTP://Example.COM:80/api/v1/x?q=1#f") == "http://example.com/api/v1/x"
    assert normalize_uri("https://example.com:443") == "https://example.com/"
    assert normalize_uri("http://localhost:8088/a") == "http://localhost:8088/a"
    assert normalize_uri("http://example.com/a") != normalize_uri("http://example.com/b")


def test_checker_iat_window_with_a_fake_clock():
    clock = Clock()
    checker = DpopChecker(iat_window=60, require_nonce=False, clock=clock)
    key, uri, tok = DpopKey(), "http://api.test/api/v1/sessions/X", "token"
    p = checker.check([key.proof("GET", uri, tok, iat=int(clock.t) - 60)], method="GET", uri=uri, access_token=tok)
    assert p.jkt == key.jkt and p.replay_ttl_s > 120  # remembered for longer than any iat it could carry
    for skew in (-61, 61):
        with pytest.raises(Exception, match="iat outside"):
            checker.check([key.proof("GET", uri, tok, iat=int(clock.t) + skew)], method="GET", uri=uri, access_token=tok)


# ---- against the app and Postgres --------------------------------------------------------------------


@pytest.fixture
def dw(client):
    """A DPoP worker in org A, enrolled with its key."""
    c = DpopCaller(client)
    c.device = c.enrol()
    return c


def sid_path(sid: str) -> str:
    return f"/api/v1/sessions/{sid}"


def err(r) -> tuple[int, str]:
    return r.status_code, r.json()["code"]


def test_the_whole_package_goes_up_with_dpop_on_both_slots(dw, superuser):
    sid = ulid()
    opened = open_body(sid, dw.device, user_id=dw.sub)
    assert dw.call("PUT", sid_path(sid), "upload", json=opened).status_code == 201
    chunk = flac("a")
    h = {"Repr-Digest": digest(chunk), "X-Chunk-Offset-Ms": "0", "X-Chunk-Duration-Ms": "30000",
         "Content-Type": "audio/flac"}
    assert dw.call("PUT", f"{sid_path(sid)}/chunks/1", "upload", headers=h, content=chunk).status_code == 201
    ev = events_ndjson()
    r = dw.call("PUT", f"{sid_path(sid)}/events/1", "upload", content=ev,
                headers={"Repr-Digest": digest(ev), "Content-Type": "application/x-ndjson"})
    assert r.status_code == 201
    m = manifest(opened, [chunk], ev)
    r = dw.call("POST", f"{sid_path(sid)}/finalize", "upload",
                json={"manifest": m, "manifest_jws": dw.key.sign_manifest(m), "events_parts": 1})
    assert r.status_code == 200, r.text
    assert dw.call("GET", sid_path(sid), "read").status_code == 200
    # The thumbprint Postgres derives from the enrolled SPKI is the one Python derives from the JWK.
    row = superuser.execute("SELECT jkt FROM app.device WHERE id = %s", (dw.device,)).fetchone()
    assert row[0] == dw.key.jkt


def test_first_call_without_a_nonce_is_challenged_then_works(client):
    c = DpopCaller(client)
    path, body = "/api/v1/devices", registration()
    body["public_key_spki"] = base64.b64encode(c.key.spki).decode()
    r = client.post(path, json=body, headers=c.headers("POST", path))
    assert err(r) == (401, "use_dpop_nonce")
    assert r.headers["www-authenticate"].startswith("DPoP ") and 'error="use_dpop_nonce"' in r.headers["www-authenticate"]
    c.nonce = r.headers["dpop-nonce"]
    r = client.post(path, json=body, headers=c.headers("POST", path))
    assert r.status_code == 201, r.text
    assert r.headers["dpop-nonce"]  # every response carries the nonce for the next proof


def test_replayed_proof_is_refused_by_any_worker(dw, pg, store, pushes):
    path = f"/api/v1/devices/{dw.device}/push-token"
    h = dw.headers("PUT", path)
    assert dw.client.put(path, json={"fcm_token": "t"}, headers=h).status_code == 204
    r = dw.client.put(path, json={"fcm_token": "t"}, headers=h)
    assert err(r) == (401, "invalid_dpop_proof")
    assert "replayed" in r.json()["detail"]
    # A second API process (another uvicorn worker or replica) sharing the nonce secret refuses it too.
    other = create_app(make_settings(pg, dpop_nonce_secret=NONCE_SECRET), store=store,
                       keys=StaticKeySource(jwks()), push=pushes)
    with TestClient(other) as c2:
        assert err(c2.put(path, json={"fcm_token": "t"}, headers=h)) == (401, "invalid_dpop_proof")
        # ... and accepts a fresh proof signed with the first process's nonce.
        assert c2.put(path, json={"fcm_token": "t"}, headers=dw.headers("PUT", path)).status_code == 204


@pytest.mark.parametrize("override, why", [
    ({"htu": "http://testserver/api/v1/sessions/01ARZ3NDEKTSV4RRFFQ69G5FAV"}, "htu"),
    ({"htu": "https://testserver/api/v1/devices/X/push-token"}, "htu"),
    ({"htm": "GET"}, "htm"),
    ({"iat_offset": -120}, "iat"),  # relative: an absolute time from collection drifts in a long run
    ({"iat_offset": 120}, "iat"),
    ({"ath": None}, "ath"),
    ({"ath": "not-the-hash"}, "ath"),
    ({"header": {"typ": "JWT"}}, "typ"),
    ({"header": {"alg": "RS256"}}, "typ or alg"),
])
def test_proofs_that_do_not_name_this_request_are_refused(dw, override, why):
    path = f"/api/v1/devices/{dw.device}/push-token"
    tok = dw.tokens["read"]
    override = dict(override)  # parametrize shares the dict between runs
    header = override.pop("header", None)
    if "iat_offset" in override:
        override["iat"] = int(time.time()) + override.pop("iat_offset")
    if override.get("ath", "") is None:
        proof = dw.key.proof("PUT", f"http://testserver{path}", None, dw.nonce)  # no ath claim at all
    else:
        proof = dw.key.proof("PUT", f"http://testserver{path}", tok, dw.nonce, header=header, **override)
    r = dw.client.put(path, json={"fcm_token": "t"}, headers={"Authorization": f"DPoP {tok}", "DPoP": proof})
    assert err(r) == (401, "invalid_dpop_proof"), why
    assert 'error="invalid_dpop_proof"' in r.headers["www-authenticate"]


def test_missing_or_doubled_proof_is_refused(dw):
    path = sid_path(ulid())
    auth = {"Authorization": f"DPoP {dw.tokens['read']}"}
    assert err(dw.client.get(path, headers=auth)) == (401, "invalid_dpop_proof")
    one = dw.headers("GET", path)["DPoP"]
    two = dw.headers("GET", path)["DPoP"]
    r = dw.client.get(path, headers=[("Authorization", auth["Authorization"]), ("DPoP", one), ("DPoP", two)])
    assert err(r) == (401, "invalid_dpop_proof")


def test_proof_from_another_key_than_the_token_is_refused(dw):
    path = sid_path(ulid())
    tok = dw.tokens["read"]
    proof = DpopKey().proof("GET", f"http://testserver{path}", tok, dw.nonce)
    r = dw.client.get(path, headers={"Authorization": f"DPoP {tok}", "DPoP": proof})
    assert err(r) == (401, "invalid_token")


def test_bound_token_sent_as_bearer_is_refused(dw):
    r = dw.client.get(sid_path(ulid()), headers={"Authorization": f"Bearer {dw.tokens['read']}"})
    assert err(r) == (401, "invalid_token")
    assert r.headers["www-authenticate"].startswith("DPoP ")


def test_dpop_scheme_with_an_unbound_token_is_refused(dw):
    path = sid_path(ulid())
    unbound = mint(dw.sub, "A", "openid read")
    proof = dw.key.proof("GET", f"http://testserver{path}", unbound, dw.nonce)
    r = dw.client.get(path, headers={"Authorization": f"DPoP {unbound}", "DPoP": proof})
    assert err(r) == (401, "invalid_token")


def test_an_org_that_requires_dpop_refuses_bearer_tokens(client):
    bearer = Caller(client, org="C")
    r = client.get(sid_path(ulid()), headers=bearer.read)
    assert err(r) == (401, "dpop_required")
    assert r.headers["www-authenticate"].startswith("DPoP ")
    # The same org with DPoP works; org A (DPoP not required) still takes bearer tokens.
    c = DpopCaller(client, org="C")
    c.enrol()
    assert c.call("GET", sid_path(ulid())).status_code == 404
    assert client.get(sid_path(ulid()), headers=Caller(client).read).status_code == 404


def test_a_newly_seeded_org_refuses_bearer_tokens(client, pg):
    admin.seed_org("org-d", "Org D", "kc-org-d", url=pg["migrate"])  # no require-dpop call
    assert err(client.get(sid_path(ulid()), headers=Caller(client, org="D").read)) == (401, "dpop_required")


def test_dpop_key_must_belong_to_an_enrolled_unrevoked_device(client, superuser):
    c = DpopCaller(client)
    assert err(c.call("GET", sid_path(ulid()))) == (403, "device_key_unknown")
    device = c.enrol()
    assert c.call("GET", sid_path(ulid())).status_code == 404
    superuser.execute("UPDATE app.device SET revoked_at = now() WHERE id = %s", (device,))
    assert err(c.call("GET", sid_path(ulid()))) == (403, "device_revoked")


def test_a_revoked_key_cannot_enrol_again_under_a_new_install(client, superuser):
    c = DpopCaller(client)
    device = c.enrol()
    superuser.execute("UPDATE app.device SET revoked_at = now() WHERE id = %s", (device,))
    body = registration()  # a new install_id, the same key and tokens
    body["public_key_spki"] = base64.b64encode(c.key.spki).decode()
    assert err(c.call("POST", "/api/v1/devices", json=body)) == (403, "device_revoked")
    n = superuser.execute("SELECT count(*) FROM app.device WHERE install_id = %s", (body["install_id"],)).fetchone()[0]
    assert n == 0
    assert superuser.execute(  # the attempt is on record, though the insert rolled back
        "SELECT detail->>'jkt' FROM app.audit_event WHERE action = 'device.revoked_key_refused' AND subject = %s",
        (body["install_id"],)).fetchone() == (c.key.jkt,)
    assert err(c.call("GET", sid_path(ulid()))) == (403, "device_revoked")


def test_another_users_device_key_does_not_count(client):
    owner = DpopCaller(client)
    owner.enrol()
    thief = DpopCaller(client, key=owner.key)  # same key, tokens for another user
    assert err(thief.call("GET", sid_path(ulid()))) == (403, "device_key_unknown")


def test_enrolment_must_register_the_key_that_signed_the_proof(client, superuser):
    c = DpopCaller(client)
    body = registration()
    body["public_key_spki"] = base64.b64encode(DpopKey().spki).decode()
    r = c.call("POST", "/api/v1/devices", json=body)
    assert err(r) == (403, "device_key_mismatch")
    n = superuser.execute("SELECT count(*) FROM app.device WHERE install_id = %s", (body["install_id"],)).fetchone()[0]
    assert n == 0  # refused enrolments leave no row
    # Re-enrolling an existing install from another key is refused too.
    body["public_key_spki"] = base64.b64encode(c.key.spki).decode()
    assert c.call("POST", "/api/v1/devices", json=body).status_code == 201
    other = DpopCaller(client, key=DpopKey())
    other.sub, other.tokens = c.sub, {s: mint(c.sub, "A", sc, cnf={"jkt": other.key.jkt})
                                      for s, sc in (("read", "openid read"), ("upload", "upload"))}
    assert err(other.call("POST", "/api/v1/devices", json=body)) == (403, "device_key_mismatch")


def test_a_device_without_a_p256_key_has_no_jkt(worker, superuser):
    r = worker.client.post("/api/v1/devices", headers=worker.read, json=registration())  # placeholder SPKI bytes
    device = r.json()["device_id"]
    assert superuser.execute("SELECT jkt FROM app.device WHERE id = %s", (device,)).fetchone()[0] is None


def test_unique_jtis_from_one_key_each_pass_once(dw):
    path = f"/api/v1/devices/{dw.device}/push-token"
    for _ in range(3):
        assert dw.call("PUT", path, json={"fcm_token": f"t-{uuid.uuid4()}"}).status_code == 204
