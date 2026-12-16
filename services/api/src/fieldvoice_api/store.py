"""Object store behind one small interface (S3 API for Garage; a local directory for development)."""

from __future__ import annotations

import asyncio
from pathlib import Path
from typing import Protocol

from .problems import unavailable


class ObjectStore(Protocol):
    async def put(self, key: str, data: bytes, content_type: str) -> None: ...
    async def get(self, key: str) -> bytes: ...
    async def delete_prefix(self, prefix: str) -> None: ...
    async def ping(self) -> None: ...


class MemoryStore:
    """Tests only."""

    def __init__(self) -> None:
        self.objects: dict[str, bytes] = {}

    async def put(self, key: str, data: bytes, content_type: str) -> None:
        self.objects[key] = data

    async def get(self, key: str) -> bytes:
        return self.objects[key]

    async def delete_prefix(self, prefix: str) -> None:
        for key in [k for k in self.objects if k.startswith(prefix + "/")]:
            del self.objects[key]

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

    async def delete_prefix(self, prefix: str) -> None:
        import shutil

        await asyncio.to_thread(shutil.rmtree, self._path(prefix), ignore_errors=True)

    async def ping(self) -> None:
        await asyncio.to_thread(self.root.mkdir, parents=True, exist_ok=True)


class S3Store:
    """S3 API (Garage in Compose). boto3 is blocking, so calls run in a worker thread."""

    def __init__(self, bucket: str, *, endpoint: str | None, region: str, access_key_id: str | None,
                 secret_access_key: str | None, client=None) -> None:
        if client is None:
            import boto3
            from botocore.config import Config

            client = boto3.client(
                "s3", endpoint_url=endpoint, region_name=region, aws_access_key_id=access_key_id,
                aws_secret_access_key=secret_access_key,
                # Path-style addressing and checksums only when required: what S3-compatible stores expect.
                config=Config(s3={"addressing_style": "path"}, request_checksum_calculation="when_required",
                              response_checksum_validation="when_required", retries={"max_attempts": 3}),
            )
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

    async def delete_prefix(self, prefix: str) -> None:
        """Every object under `prefix/`, a page (≤ 1000 keys, the DeleteObjects limit) at a time."""
        while True:
            page = await self._call(self.client.list_objects_v2, Prefix=prefix + "/", MaxKeys=1000)
            keys = [{"Key": o["Key"]} for o in page.get("Contents", [])]
            if not keys:
                return
            await self._call(self.client.delete_objects, Delete={"Objects": keys, "Quiet": True})

    async def ping(self) -> None:
        await self._call(self.client.head_bucket)
