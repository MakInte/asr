"""Pure logic, no database: digests, JCS, token verification, organization claims, object stores."""

from __future__ import annotations

import asyncio
import hashlib
import time

import boto3
import jwt
import pytest
from cryptography.hazmat.primitives.asymmetric import ec, rsa
from moto import mock_aws

from fieldvoice_api.auth import StaticKeySource, Verifier, organization
from fieldvoice_api.digest import jcs, parse_repr_digest, repr_digest
from fieldvoice_api.problems import ApiError
from fieldvoice_api.store import FileStore, MemoryStore, S3Store

from .conftest import AUDIENCE, ISSUER, jwks, mint


# ---- Repr-Digest (RFC 9530) ------------------------------------------------------------------

def test_repr_digest_round_trip_and_known_vector():
    sha = hashlib.sha256(b"hello").digest()
    assert repr_digest(sha) == "sha-256=:LPJNul+wow4m6DsqxbninhsWHlwfp0JecwQzYpOLmCQ=:"  # same as the Kotlin test
    assert parse_repr_digest(repr_digest(sha)) == sha


def test_repr_digest_picks_sha256_from_a_dictionary():
    sha = hashlib.sha256(b"x").digest()
    assert parse_repr_digest(f"sha-512=:AAAA:, {repr_digest(sha)}") == sha


@pytest.mark.parametrize("bad", [None, "", "sha-256=abc", "sha-256=:not base64!:", "sha-256=:AAAA:", "md5=:AAAA:"])
def test_repr_digest_rejects(bad):
    with pytest.raises(ApiError) as e:
        parse_repr_digest(bad)
    assert (e.value.status, e.value.code) == (400, "invalid_request")


# ---- JCS (RFC 8785) --------------------------------------------------------------------------

def test_jcs_sorts_keys_without_whitespace_and_keeps_unicode():
    assert jcs({"b": 1, "a": [True, None, "é"], "c": {"z": 1.0, "y": 0.5}}) == \
        '{"a":[true,null,"é"],"b":1,"c":{"y":0.5,"z":1}}'.encode()


def test_jcs_rejects_nan():
    with pytest.raises(ValueError):
        jcs({"x": float("nan")})


# ---- organization claim ----------------------------------------------------------------------

@pytest.mark.parametrize("claim, expected", [
    (["acme"], (None, "acme")),
    ("acme", (None, "acme")),
    ({"acme": {"id": "42"}}, ("42", "acme")),
    ({"acme": {}}, (None, "acme")),
])
def test_organization_claim_forms(claim, expected):
    assert organization({"organization": claim}) == expected


@pytest.mark.parametrize("claim", [None, [], ["a", "b"], {"a": {}, "b": {}}, [1]])
def test_exactly_one_organization(claim):
    with pytest.raises(ApiError) as e:
        organization({} if claim is None else {"organization": claim})
    assert e.value.code == "org_missing"


# ---- token verification ----------------------------------------------------------------------

def verifier() -> Verifier:
    return Verifier(StaticKeySource(jwks()), issuer=ISSUER, audience=AUDIENCE, algorithms=["RS256", "ES256", "HS256"])


def test_valid_token():
    tok = verifier().verify("Bearer " + mint("u1", "A", "openid upload", roles=("supervisor", "bogus")))
    assert tok.sub == "u1" and tok.scopes == {"openid", "upload"}
    assert tok.org_id_claim == "kc-org-a" and tok.org_alias == "org-a"
    assert tok.roles == ("supervisor",)  # unknown roles dropped


@pytest.mark.parametrize("make", [
    lambda: None,
    lambda: "Basic abc",
    lambda: "Bearer not-a-jwt",
    lambda: "Bearer " + mint("u", iss="https://evil"),
    lambda: "Bearer " + mint("u", aud="other-api"),
    lambda: "Bearer " + mint("u", exp=int(time.time()) - 3600),
    lambda: "Bearer " + mint("u", key=rsa.generate_private_key(public_exponent=65537, key_size=2048)),  # wrong key
    lambda: "Bearer " + mint("u", kid="unknown"),
    lambda: "Bearer " + jwt.encode({"sub": "u"}, None, algorithm="none"),
    lambda: "Bearer " + jwt.encode({"iss": ISSUER, "aud": AUDIENCE, "sub": "u", "exp": 2**40, "iat": 1},
                                   "k" * 32, algorithm="HS256", headers={"kid": "test-key-1"}),  # HMAC confusion
    lambda: "Bearer " + mint("u", key=ec.generate_private_key(ec.SECP256R1()), alg="ES256"),
])
def test_invalid_tokens_are_401(make):
    with pytest.raises(ApiError) as e:
        verifier().verify(make())
    assert (e.value.status, e.value.code) == (401, "unauthenticated")


def test_hmac_is_never_allowed_even_if_configured():
    assert "HS256" not in verifier().algorithms


# ---- object stores ---------------------------------------------------------------------------

def run(coro):
    return asyncio.run(coro)


def test_memory_and_file_store(tmp_path):
    for s in (MemoryStore(), FileStore(tmp_path)):
        run(s.ping())
        run(s.put("org/x/s/1/audio/00001-ab.flac", b"fLaC1", "audio/flac"))
        assert run(s.get("org/x/s/1/audio/00001-ab.flac")) == b"fLaC1"
    with pytest.raises(ValueError):
        run(FileStore(tmp_path).put("../escape", b"", "x"))


@mock_aws
def test_s3_store_against_moto():
    client = boto3.client("s3", region_name="us-east-1")
    client.create_bucket(Bucket="fv-audio")
    s = S3Store("fv-audio", endpoint=None, region="us-east-1", access_key_id=None, secret_access_key=None,
                client=client)
    run(s.ping())
    run(s.put("org/x/s/1/audio/00001-ab.flac", b"fLaC1", "audio/flac"))
    assert run(s.get("org/x/s/1/audio/00001-ab.flac")) == b"fLaC1"
    assert client.head_object(Bucket="fv-audio", Key="org/x/s/1/audio/00001-ab.flac")["ContentType"] == "audio/flac"


def delete_prefix_contract(s) -> None:
    """Every object under the session's prefix goes; a sibling whose id shares the prefix text stays."""
    for k in ("org/x/s/1/audio/00001-ab.flac", "org/x/s/1/events/00001-cd.jsonl", "org/x/s/10/audio/00001-ef.flac"):
        run(s.put(k, b"fLaC", "audio/flac"))
    run(s.delete_prefix("org/x/s/1"))
    for k in ("org/x/s/1/audio/00001-ab.flac", "org/x/s/1/events/00001-cd.jsonl"):
        with pytest.raises((KeyError, FileNotFoundError, ApiError)):
            run(s.get(k))
    assert run(s.get("org/x/s/10/audio/00001-ef.flac")) == b"fLaC"
    run(s.delete_prefix("org/x/s/1"))  # nothing left: a no-op
    assert run(s.list_prefix("org/x/s/1")) == []
    assert run(s.list_prefix("org/x/s/10")) == ["org/x/s/10/audio/00001-ef.flac"]
    run(s.delete("org/x/s/10/audio/00001-ef.flac"))  # one object (a dropped squatted chunk)
    run(s.delete("org/x/s/10/audio/00001-ef.flac"))  # gone already: a no-op
    assert run(s.list_prefix("org/x/s/10")) == []


def test_delete_prefix_memory_and_file(tmp_path):
    for s in (MemoryStore(), FileStore(tmp_path)):
        delete_prefix_contract(s)


@mock_aws
def test_delete_prefix_s3():
    client = boto3.client("s3", region_name="us-east-1")
    client.create_bucket(Bucket="fv-audio")
    delete_prefix_contract(S3Store("fv-audio", endpoint=None, region="us-east-1", access_key_id=None,
                                   secret_access_key=None, client=client))


@mock_aws
def test_s3_store_failure_is_503():
    client = boto3.client("s3", region_name="us-east-1")  # bucket missing
    s = S3Store("missing", endpoint=None, region="us-east-1", access_key_id=None, secret_access_key=None, client=client)
    with pytest.raises(ApiError) as e:
        run(s.ping())
    assert (e.value.status, e.value.code) == (503, "dependency_unavailable")


@mock_aws
def test_s3_put_locked_sets_compliance_retention():
    """The audit anchor (audit.py): S3 Object Lock in compliance mode, so the head can't be rewritten."""
    client = boto3.client("s3", region_name="us-east-1")
    client.create_bucket(Bucket="fv-audit", ObjectLockEnabledForBucket=True)
    s = S3Store("fv-audit", endpoint=None, region="us-east-1", access_key_id=None, secret_access_key=None,
                client=client)
    run(s.put_locked("audit-anchors/o/00000000000000000001.json", b"{}", "application/json", days=30))
    head = client.head_object(Bucket="fv-audit", Key="audit-anchors/o/00000000000000000001.json")
    assert head["ObjectLockMode"] == "COMPLIANCE" and head["ObjectLockRetainUntilDate"]
