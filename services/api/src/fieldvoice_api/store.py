"""Object store behind one small interface (S3 API for SeaweedFS; a local directory for development).

Two buckets (plan phase 0.1): `fv-audio` for uploads, plain, so a discarded or expired object is really
gone; and `fv-evidence` for audit anchors and later evidence, created with versioning and S3 Object Lock so
`put_locked` objects can't be deleted or shortened by anyone, the bucket owner included (compliance mode).
`ensure_buckets` creates both; `fieldvoice-admin init-store` runs it at install.
"""

from __future__ import annotations

import asyncio
from pathlib import Path
from typing import Protocol

from .problems import unavailable


class ObjectStore(Protocol):
    async def put(self, key: str, data: bytes, content_type: str) -> None: ...
    async def get(self, key: str) -> bytes: ...
    async def delete(self, key: str) -> None: ...
    async def exists(self, key: str) -> bool: ...
    async def delete_prefix(self, prefix: str) -> None: ...
    async def list_prefix(self, prefix: str) -> list[str]: ...
    async def put_locked(self, key: str, data: bytes, content_type: str, days: int) -> None: ...
    async def ping(self) -> None: ...


class MemoryStore:
    """Tests only."""

    def __init__(self) -> None:
        self.objects: dict[str, bytes] = {}

    async def put(self, key: str, data: bytes, content_type: str) -> None:
        self.objects[key] = data

    async def get(self, key: str) -> bytes:
        return self.objects[key]

    async def delete(self, key: str) -> None:
        self.objects.pop(key, None)

    async def exists(self, key: str) -> bool:
        return key in self.objects

    async def delete_prefix(self, prefix: str) -> None:
        for key in [k for k in self.objects if k.startswith(prefix + "/")]:
            del self.objects[key]

    async def list_prefix(self, prefix: str) -> list[str]:
        return sorted(k for k in self.objects if k.startswith(prefix + "/"))

    async def put_locked(self, key: str, data: bytes, content_type: str, days: int) -> None:
        if key in self.objects:
            raise ValueError(f"{key} is locked")
        self.objects[key] = data

    async def ping(self) -> None:
        return None


class FileStore:
    """A directory tree; keys are server-generated (no client input), so no traversal check is needed
    beyond refusing `..` defensively."""

    def __init__(self, root: str | Path) -> None:
        self.root = Path(root)

    def _path(self, key: str) -> Path:
        if ".." in key.split("/") or key.startswith("/"):
            raise ValueError(f"bad key {key!r}")
        return self.root / key

    async def put(self, key: str, data: bytes, content_type: str) -> None:
        def write() -> None:
            path = self._path(key)
            path.parent.mkdir(parents=True, exist_ok=True)
            tmp = path.with_suffix(path.suffix + ".part")
            tmp.write_bytes(data)
            tmp.replace(path)  # atomic: a reader never sees half a chunk

        await asyncio.to_thread(write)

    async def get(self, key: str) -> bytes:
        return await asyncio.to_thread(self._path(key).read_bytes)

    async def delete(self, key: str) -> None:
        await asyncio.to_thread(self._path(key).unlink, missing_ok=True)

    async def exists(self, key: str) -> bool:
        return await asyncio.to_thread(self._path(key).is_file)

    async def delete_prefix(self, prefix: str) -> None:
        import shutil

        await asyncio.to_thread(shutil.rmtree, self._path(prefix), ignore_errors=True)

    async def list_prefix(self, prefix: str) -> list[str]:
        def walk() -> list[str]:
            base = self._path(prefix)
            if not base.is_dir():
                return []
            return sorted(f"{prefix}/{p.relative_to(base).as_posix()}" for p in base.rglob("*")
                          if p.is_file() and not p.name.endswith(".part"))

        return await asyncio.to_thread(walk)

    async def put_locked(self, key: str, data: bytes, content_type: str, days: int) -> None:
        # A directory can't hold a retention lock: development only, so it is a plain write.
        await self.put(key, data, content_type)

    async def ping(self) -> None:
        await asyncio.to_thread(self.root.mkdir, parents=True, exist_ok=True)


class S3Store:
    """S3 API (SeaweedFS in Compose). boto3 is blocking, so calls run in a worker thread."""

    def __init__(self, bucket: str, *, endpoint: str | None, region: str, access_key_id: str | None,
                 secret_access_key: str | None, client=None) -> None:
        if client is None:
            client = s3_client(endpoint, region, access_key_id, secret_access_key)
        self.client, self.bucket = client, bucket

    async def _call(self, fn, **kwargs):
        from botocore.exceptions import BotoCoreError, ClientError

        try:
            return await asyncio.to_thread(fn, Bucket=self.bucket, **kwargs)
        except (BotoCoreError, ClientError) as e:
            raise unavailable(f"object store: {type(e).__name__}") from e

    async def put(self, key: str, data: bytes, content_type: str) -> None:
        await self._call(self.client.put_object, Key=key, Body=data, ContentType=content_type)

    async def get(self, key: str) -> bytes:
        r = await self._call(self.client.get_object, Key=key)
        return await asyncio.to_thread(r["Body"].read)

    async def delete(self, key: str) -> None:
        await self._call(self.client.delete_object, Key=key)

    async def exists(self, key: str) -> bool:
        """HEAD the object: how retention checks a deletion took (plan 5.5)."""
        from botocore.exceptions import BotoCoreError, ClientError

        try:
            await asyncio.to_thread(self.client.head_object, Bucket=self.bucket, Key=key)
            return True
        except ClientError as e:
            if e.response.get("Error", {}).get("Code") in ("404", "NoSuchKey", "NotFound"):
                return False
            raise unavailable(f"object store: {type(e).__name__}") from e
        except BotoCoreError as e:
            raise unavailable(f"object store: {type(e).__name__}") from e

    async def delete_prefix(self, prefix: str) -> None:
        """Every object under `prefix/`, a page (≤ 1000 keys, the DeleteObjects limit) at a time."""
        while True:
            page = await self._call(self.client.list_objects_v2, Prefix=prefix + "/", MaxKeys=1000)
            keys = [{"Key": o["Key"]} for o in page.get("Contents", [])]
            if not keys:
                return
            await self._call(self.client.delete_objects, Delete={"Objects": keys, "Quiet": True})

    async def list_prefix(self, prefix: str) -> list[str]:
        keys: list[str] = []
        token: dict[str, str] = {}
        while True:
            page = await self._call(self.client.list_objects_v2, Prefix=prefix + "/", **token)
            keys += [o["Key"] for o in page.get("Contents", [])]
            if not page.get("IsTruncated"):
                return sorted(keys)
            token = {"ContinuationToken": page["NextContinuationToken"]}

    async def put_locked(self, key: str, data: bytes, content_type: str, days: int) -> None:
        """S3 Object Lock, compliance mode: nobody, the bucket owner included, can delete or overwrite the
        object version before the date. The bucket must have been created with Object Lock enabled."""
        from datetime import UTC, datetime, timedelta

        until = datetime.now(UTC) + timedelta(days=days)
        await self._call(self.client.put_object, Key=key, Body=data, ContentType=content_type,
                         ObjectLockMode="COMPLIANCE", ObjectLockRetainUntilDate=until)

    async def ping(self) -> None:
        await self._call(self.client.head_bucket)


def s3_client(endpoint: str | None, region: str, access_key_id: str | None, secret_access_key: str | None):
    import boto3
    from botocore.config import Config

    return boto3.client(
        "s3", endpoint_url=endpoint, region_name=region, aws_access_key_id=access_key_id,
        aws_secret_access_key=secret_access_key,
        # Path-style addressing and checksums only when required: what S3-compatible stores expect.
        config=Config(s3={"addressing_style": "path"}, request_checksum_calculation="when_required",
                      response_checksum_validation="when_required", retries={"max_attempts": 3}),
    )


def ensure_buckets(client, bucket: str, evidence_bucket: str) -> list[str]:
    """Creates `bucket` (plain) and `evidence_bucket` (versioning + Object Lock) if missing; idempotent.
    Returns what it created. Refuses an existing evidence bucket without Object Lock: S3 can't turn it on
    afterwards, and anchors written there could be deleted."""
    from botocore.exceptions import ClientError

    existing = {b["Name"] for b in client.list_buckets().get("Buckets", [])}
    made = []
    if bucket not in existing:
        client.create_bucket(Bucket=bucket)
        made.append(bucket)
    if evidence_bucket not in existing:
        client.create_bucket(Bucket=evidence_bucket, ObjectLockEnabledForBucket=True)
        made.append(evidence_bucket)
    try:
        cfg = client.get_object_lock_configuration(Bucket=evidence_bucket)["ObjectLockConfiguration"]
    except ClientError as e:
        raise RuntimeError(f"bucket {evidence_bucket} has no Object Lock ({e.response['Error']['Code']}); "
                           "it must be created with it") from e
    if cfg.get("ObjectLockEnabled") != "Enabled":
        raise RuntimeError(f"bucket {evidence_bucket} has no Object Lock; it must be created with it")
    return made
