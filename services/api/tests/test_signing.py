"""Signed manifest and signed receipt (plan 13 T5.4, 10 §6.4, 12 R4)."""

from __future__ import annotations

import base64
import json

import pytest
from cryptography.hazmat.primitives.asymmetric import ec

from fieldvoice_api import admin
from fieldvoice_api.digest import jcs
from fieldvoice_api.dpop import b64u, jwk_thumbprint
from fieldvoice_api.signing import (ENDORSEMENT_TYP, MANIFEST_TYP, RECEIPT_TYP, ReceiptKeys, SignatureError,
                                    derive_key, jwk_of, public_key_of, sign_jws, verify_jws, verify_manifest)

from .conftest import RECEIPT_SECRET, Caller, DpopKey, events_ndjson, flac, manifest, receipt_payload
from .test_api import finalize, open_session, put_chunk, put_events


def completed(c: Caller, tag: str = "a"):
    """A session with every part stored, so finalize answers 200 with a receipt."""
    sid, opened, _ = open_session(c)
    assert put_chunk(c, sid, 1, flac(tag)).status_code == 201
    assert put_events(c, sid, 1, events_ndjson()).status_code == 201
    return sid, manifest(opened, [flac(tag)], events_ndjson())


def walk(pinned: dict, receipt: dict) -> dict:
    """The phone's rule: from the pinned key, follow endorsements to the receipt's kid; then verify."""
    key = pinned
    kid = json.loads(base64.urlsafe_b64decode(receipt["jws"].split(".")[0] + "=="))["kid"]
    for e in receipt["endorsements"]:
        if key["kid"] == kid:
            break
        header, body = verify_jws(public_key_of(key["jwk"]), e, ENDORSEMENT_TYP) if \
            json.loads(base64.urlsafe_b64decode(e.split(".")[0] + "=="))["kid"] == key["kid"] else (None, None)
        if body is not None:
            nxt = json.loads(body)
            assert jwk_thumbprint(nxt["jwk"]) == nxt["kid"]
            key = {"kid": nxt["kid"], "jwk": nxt["jwk"]}
    return receipt_payload(receipt, key)


# ---- manifest signature --------------------------------------------------------------------------

def test_manifest_signed_by_the_device_is_accepted_and_kept(worker, superuser):
    sid, m = completed(worker)
    jws = worker.sign(m)
    assert finalize(worker, sid, m, jws=jws).status_code == 200
    assert superuser.execute("SELECT manifest_jws FROM app.session WHERE id = %s", (sid,)).fetchone()[0] == jws


@pytest.mark.parametrize("how", ["tampered manifest", "another key", "attached payload", "wrong typ",
                                 "not a jws", "alg none"])
def test_a_bad_manifest_signature_is_refused(worker, how):
    sid, m = completed(worker)
    signed = worker.sign(m)
    jws = {
        "tampered manifest": worker.sign({**m, "end": {**m["end"], "reason": "tampered"}}),
        "another key": DpopKey().sign_manifest(m),
        "attached payload": sign_jws(worker.key.priv, {"typ": MANIFEST_TYP}, jcs(m)),
        "wrong typ": sign_jws(worker.key.priv, {"typ": "JWT"}, jcs(m), detached=True),
        "not a jws": "x.y",
        "alg none": b64u(json.dumps({"alg": "none", "typ": MANIFEST_TYP}).encode()) + ".." + signed.split("..")[1],
    }[how]
    r = finalize(worker, sid, m, jws=jws)
    assert (r.status_code, r.json()["code"]) == (422, "manifest_signature_invalid"), r.text
    assert finalize(worker, sid, m, jws=signed).status_code == 200  # nothing was stored by the refusal


def test_a_manifest_signed_by_another_device_is_refused(client):
    """Same user, two devices: device B's key can't finalize device A's session."""
    alice = Caller(client)
    sid, m = completed(alice)
    other_phone = DpopKey()
    alice.key, original = other_phone, alice.key
    alice.enrol()  # alice's second device, with its own key
    r = finalize(alice, sid, m)  # signed with the second device's key
    assert (r.status_code, r.json()["code"]) == (422, "manifest_signature_invalid")
    alice.key = original
    assert finalize(alice, sid, m).status_code == 200


def test_finalize_without_a_signature_is_invalid(worker):
    sid, m = completed(worker)
    r = worker.client.post(f"/api/v1/sessions/{sid}/finalize", headers=worker.upload,
                           json={"manifest": m, "events_parts": 1})
    assert (r.status_code, r.json()["code"]) == (400, "invalid_request")


def test_a_device_with_a_placeholder_key_cant_finalize():
    with pytest.raises(SignatureError, match="not a public key"):
        verify_manifest(b"spki-bytes", "a..b", {})
    with pytest.raises(SignatureError, match="without a public key"):
        verify_manifest(None, "a..b", {})


# ---- receipt -------------------------------------------------------------------------------------

def test_enrolment_pins_the_org_key_that_signs_receipts(client):
    a, b = Caller(client), Caller(client)
    a.enrol(), b.enrol()
    assert a.receipt_key == b.receipt_key  # one key per org
    assert a.receipt_key["kid"] == jwk_thumbprint(a.receipt_key["jwk"])
    other_org = Caller(client, "B")
    other_org.enrol()
    assert other_org.receipt_key["kid"] != a.receipt_key["kid"]


def test_a_tampered_receipt_or_another_orgs_key_is_rejected(client):
    worker, outsider = Caller(client), Caller(client, "B")
    outsider.enrol()
    sid, m = completed(worker)
    rc = finalize(worker, sid, m).json()["receipt"]
    assert receipt_payload(rc, worker.receipt_key)["session_id"] == sid

    h, p, sig = rc["jws"].split(".")
    body = json.loads(base64.urlsafe_b64decode(p + "=="))
    body["chunks"][0]["sha256"] = "0" * 64
    tampered = {**rc, "jws": f"{h}.{b64u(jcs(body))}.{sig}"}
    with pytest.raises(SignatureError):
        receipt_payload(tampered, worker.receipt_key)
    with pytest.raises(SignatureError):
        receipt_payload(rc, outsider.receipt_key)  # another org's key


def test_rotation_is_endorsed_by_the_previous_key(pg, client):
    admin.seed_org("org-r", "Org R", "kc-org-r", url=pg["migrate"])
    admin.require_dpop("org-r", False, url=pg["migrate"])
    early = Caller(client, "R")
    sid, m = completed(early)
    first = finalize(early, sid, m).json()["receipt"]
    pinned = early.receipt_key  # what this phone pinned at its enrolment
    assert first["endorsements"] == [] and walk(pinned, first)["session_id"] == sid

    kid2 = admin.rotate_receipt_key("org-r", RECEIPT_SECRET, url=pg["migrate"])
    kid3 = admin.rotate_receipt_key("org-r", RECEIPT_SECRET, url=pg["migrate"])
    sid, m = completed(early, "b")
    rc = finalize(early, sid, m).json()["receipt"]
    assert len(rc["endorsements"]) == 2
    with pytest.raises(SignatureError):
        receipt_payload(rc, pinned)  # the pinned key alone doesn't verify the new receipt …
    assert walk(pinned, rc)["session_id"] == sid  # … the endorsement chain from it does

    late = Caller(client, "R")
    late.enrol()
    assert late.receipt_key["kid"] == kid3 != kid2  # a new phone pins the current key

    # A key that isn't endorsed by the chain is never reached.
    forged = ec.generate_private_key(ec.SECP256R1())
    fake = {**rc, "jws": sign_jws(forged, {"typ": RECEIPT_TYP, "kid": jwk_thumbprint(jwk_of(forged.public_key()))},
                                  jcs({k: rc[k] for k in ("session_id", "chunks", "manifest_sha256", "stored_at")}))}
    with pytest.raises(SignatureError):
        walk(pinned, fake)


def test_receipt_keys_are_derived_and_a_changed_secret_fails_loudly():
    one = derive_key("s1", "org", 1)
    assert jwk_of(one.public_key()) == jwk_of(derive_key("s1", "org", 1).public_key())
    assert jwk_of(one.public_key()) != jwk_of(derive_key("s1", "org", 2).public_key())
    assert jwk_of(one.public_key()) != jwk_of(derive_key("s1", "org2", 1).public_key())
    kid = jwk_thumbprint(jwk_of(one.public_key()))
    assert ReceiptKeys("s1").key("org", 1, kid).kid == kid
    with pytest.raises(RuntimeError, match="FV_RECEIPT_KEY_SECRET"):
        ReceiptKeys("s2").key("org", 1, kid)


# ---- upload key (T5.7) ---------------------------------------------------------------------------

def test_no_upload_key_until_the_admin_makes_one(pg, client, tmp_path):
    from cryptography.hazmat.primitives import serialization

    from fieldvoice_api.signing import HPKE_ALG, UPLOAD_KEY_TYP

    admin.seed_org("org-u", "Org U", "kc-org-u", url=pg["migrate"])
    admin.require_dpop("org-u", False, url=pg["migrate"])
    early = Caller(client, "U")
    early.enrol()
    assert early.upload_key is None  # baseline: hardened mode stays off

    pem = tmp_path / "upload.pem"
    kid = admin.create_upload_key("org-u", str(pem), url=pg["migrate"])
    assert pem.stat().st_mode & 0o777 == 0o600
    priv = serialization.load_pem_private_key(pem.read_bytes(), None)

    early.enrol()  # a check-in picks it up
    up = early.upload_key
    assert up["kid"] == kid == jwk_thumbprint(up["jwk"]) and up["alg"] == HPKE_ALG
    assert up["jwk"] == jwk_of(priv.public_key())  # the file holds its private half
    header, body = verify_jws(public_key_of(early.receipt_key["jwk"]), up["jws"], UPLOAD_KEY_TYP)
    assert header["kid"] == early.receipt_key["kid"]
    assert json.loads(body) == {"org_id": json.loads(body)["org_id"], "kid": kid, "jwk": up["jwk"], "alg": HPKE_ALG}

    other = Caller(client, "B")
    other.enrol()
    assert other.upload_key is None or other.upload_key["kid"] != kid  # another org's key never leaks

    kid2 = admin.create_upload_key("org-u", str(tmp_path / "upload2.pem"), url=pg["migrate"])
    early.enrol()
    assert early.upload_key["kid"] == kid2 != kid  # the newest one
    with pytest.raises(FileExistsError):
        admin.create_upload_key("org-u", str(pem), url=pg["migrate"])  # never overwrites a private key


def test_upload_key_signed_after_a_receipt_key_rotation_walks_from_the_pin(pg, client, tmp_path):
    from fieldvoice_api.signing import UPLOAD_KEY_TYP

    admin.seed_org("org-v", "Org V", "kc-org-v", url=pg["migrate"])
    admin.require_dpop("org-v", False, url=pg["migrate"])
    phone = Caller(client, "V")
    phone.enrol()
    pinned = phone.receipt_key
    admin.rotate_receipt_key("org-v", RECEIPT_SECRET, url=pg["migrate"])
    admin.create_upload_key("org-v", str(tmp_path / "v.pem"), url=pg["migrate"])
    phone.enrol()
    up = phone.upload_key
    with pytest.raises(SignatureError):
        verify_jws(public_key_of(pinned["jwk"]), up["jws"], UPLOAD_KEY_TYP)  # signed by the new receipt key
    (e,) = up["endorsements"]
    _, body = verify_jws(public_key_of(pinned["jwk"]), e, ENDORSEMENT_TYP)
    verify_jws(public_key_of(json.loads(body)["jwk"]), up["jws"], UPLOAD_KEY_TYP)  # reachable from the pin
