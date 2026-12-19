"""The object store against SeaweedFS, the S3 server Compose ships (plan phase 0.1).

The same calls the api makes, on a real bucket; and the evidence bucket's Object Lock in compliance mode:
nobody, the bucket owner included, can delete a locked object's version or shorten its lock. The upload
tests themselves run against SeaweedFS with `FV_TEST_STORE=seaweedfs` (conftest `store`).
"""

from __future__ import annotations

import asyncio
import json
import uuid
from datetime import UTC, datetime, timedelta

import pytest
from botocore.exceptions import ClientError

from fieldvoice_api import admin
from fieldvoice_api.store import FileStore, MemoryStore, S3Store, ensure_buckets

from .conftest import Caller


def s3_store(seaweed, evidence: bool = False) -> S3Store:
    return S3Store(seaweed["evidence" if evidence else "bucket"], endpoint=None, region="us-east-1",
                   access_key_id=None, secret_access_key=None, client=seaweed["client"])


def run(coro):
    return asyncio.run(coro)


@pytest.fixture(params=["memory", "file", "seaweedfs"])
def any_store(request, tmp_path):
    if request.param == "file":
        return FileStore(tmp_path)
    return MemoryStore() if request.param == "memory" else s3_store(request.getfixturevalue("seaweed"))


def test_put_get_list_and_delete_behave_alike(any_store):
    p = f"t/{uuid.uuid4().hex}"
    run(any_store.ping())
    for i in (2, 1, 3):
        run(any_store.put(f"{p}/a/{i}", f"chunk {i}".encode(), "application/octet-stream"))
    run(any_store.put(f"{p}x/other", b"not under the prefix", "text/plain"))
    assert run(any_store.list_prefix(p)) == [f"{p}/a/1", f"{p}/a/2", f"{p}/a/3"]
    assert run(any_store.get(f"{p}/a/2")) == b"chunk 2"
    assert run(any_store.exists(f"{p}/a/2")) and not run(any_store.exists(f"{p}/a/9"))
    run(any_store.delete(f"{p}/a/2"))
    assert not run(any_store.exists(f"{p}/a/2"))   # how retention checks a deletion (plan 5.5)
    run(any_store.delete(f"{p}/a/2"))  # a second delete is not an error
    assert run(any_store.list_prefix(p)) == [f"{p}/a/1", f"{p}/a/3"]
    run(any_store.delete_prefix(p))
    assert run(any_store.list_prefix(p)) == []
    assert run(any_store.list_prefix(p + "x")) == [f"{p}x/other"]


def test_delete_prefix_pages_past_a_thousand_keys(seaweed):
    store, p = s3_store(seaweed), f"t/{uuid.uuid4().hex}"

    async def fill():
        gate = asyncio.Semaphore(8)  # a burst of 1005 at once costs SeaweedFS hundreds of MB

        async def put(i: int) -> None:
            async with gate:
                await store.put(f"{p}/{i:05d}", b"x", "text/plain")

        await asyncio.gather(*(put(i) for i in range(1005)))

    run(fill())
    assert len(run(store.list_prefix(p))) == 1005
    run(store.delete_prefix(p))
    assert run(store.list_prefix(p)) == []


def test_the_upload_bucket_keeps_no_old_versions(seaweed):
    """A discarded recording must really be gone: no versioning on fv-audio."""
    c = seaweed["client"]
    assert c.get_bucket_versioning(Bucket=seaweed["bucket"]).get("Status") is None


def test_a_locked_object_cannot_be_deleted_or_unlocked(seaweed):
    c, bucket = seaweed["client"], seaweed["evidence"]
    store, key = s3_store(seaweed, evidence=True), f"t/{uuid.uuid4().hex}.json"
    run(store.put_locked(key, b'{"seq": 1}', "application/json", days=1))
    [version] = c.list_object_versions(Bucket=bucket, Prefix=key)["Versions"]
    vid = version["VersionId"]
    retention = c.get_object_retention(Bucket=bucket, Key=key, VersionId=vid)["Retention"]
    assert retention["Mode"] == "COMPLIANCE" and retention["RetainUntilDate"] > datetime.now(UTC) + timedelta(hours=23)

    for kw in ({}, {"BypassGovernanceRetention": True}):  # compliance mode: no bypass either
        with pytest.raises(ClientError) as e:
            c.delete_object(Bucket=bucket, Key=key, VersionId=vid, **kw)
        assert e.value.response["Error"]["Code"] == "AccessDenied"
    out = c.delete_objects(Bucket=bucket, Delete={"Objects": [{"Key": key, "VersionId": vid}]})
    assert [err["Key"] for err in out.get("Errors", [])] == [key] and not out.get("Deleted")
    for retention in ({"Mode": "COMPLIANCE", "RetainUntilDate": datetime.now(UTC) + timedelta(seconds=5)},
                      {"Mode": "GOVERNANCE", "RetainUntilDate": retention["RetainUntilDate"]}):
        with pytest.raises(ClientError) as e:
            c.put_object_retention(Bucket=bucket, Key=key, VersionId=vid, Retention=retention)
        assert e.value.response["Error"]["Code"] == "AccessDenied"

    # The store's own delete and an overwrite only hide it behind newer versions; the locked one stays.
    run(store.delete(key))
    run(store.put(key, b"rewritten", "application/json"))
    assert c.get_object(Bucket=bucket, Key=key, VersionId=vid)["Body"].read() == b'{"seq": 1}'


def test_ensure_buckets_is_idempotent_and_refuses_an_evidence_bucket_without_lock(seaweed):
    c = seaweed["client"]
    assert ensure_buckets(c, seaweed["bucket"], seaweed["evidence"]) == []
    plain = f"fv-plain-{uuid.uuid4().hex[:8]}"
    c.create_bucket(Bucket=plain)
    with pytest.raises(RuntimeError, match="Object Lock"):
        ensure_buckets(c, seaweed["bucket"], plain)


def test_audit_anchors_go_to_the_evidence_bucket_under_lock(seaweed, client, pg):
    """`fieldvoice-admin audit-anchor` with FV_AUDIT_LOCK_DAYS on SeaweedFS: the anchor can't be removed,
    so a rewrite of the chain below it stays detectable (test_audit covers the detection)."""
    Caller(client).enrol()  # org-a has audit events
    evidence = s3_store(seaweed, evidence=True)
    anchor = admin.audit_anchor("org-a", objects=evidence, lock_days=1, url=pg["migrate"])
    key = f"{admin.anchor_prefix(anchor['org_id'])}/{anchor['seq']:020d}.json"
    c = seaweed["client"]
    [vid] = [v["VersionId"] for v in c.list_object_versions(Bucket=seaweed["evidence"], Prefix=key)["Versions"]]
    with pytest.raises(ClientError):
        c.delete_object(Bucket=seaweed["evidence"], Key=key, VersionId=vid)
    assert json.loads(run(evidence.get(key)))["hash"] == anchor["hash"]
    assert admin.audit_verify("org-a", objects=evidence, url=pg["migrate"])[1] == []
