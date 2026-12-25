"""Object-store backup (plan 6.3, SRV-OPS-2): an hourly mirror of both buckets onto the backup disk or NAS.

    fieldvoice-admin backup-objects /backup/objects [--every 3600]
    fieldvoice-admin restore-objects /backup/objects

`mirror()` copies every object that is new or changed (by ETag) into `DEST/<bucket>/data/<key>` and keeps
`DEST/<bucket>/index.json` (ETag, size, content type and, in the evidence bucket, the Object Lock mode and
retain-until date). An object gone from the store is deleted from the mirror too: retention's deletions
(plan 5.5) must reach the backup, or deleted audio would live on there. Only current versions are copied.
`DEST/last-sync.json` says when the last full pass ended; monitoring reads its age (plan 6.4).

`restore()` makes the buckets (evidence with Object Lock, as `init-store` does) and puts every object back,
re-applying a lock whose date hasn't passed. Postgres has its own backup (WAL archive + base backups); the
restore drill (`birdseye restore-drill`) puts both back and measures RPO and RTO.
"""

from __future__ import annotations

import json
import os
import time
from datetime import UTC, datetime
from pathlib import Path, PurePosixPath
from typing import Any


def _now() -> str:
    return datetime.now(UTC).replace(microsecond=0).isoformat()


def _local(root: Path, key: str) -> Path:
    p = PurePosixPath(key)
    if p.is_absolute() or ".." in p.parts or not key:
        raise ValueError(f"unsafe object key {key!r}")
    return root / "data" / Path(*p.parts)


def _write_json(path: Path, value: Any) -> None:
    tmp = path.with_name(f".{path.name}.tmp")
    tmp.write_text(json.dumps(value, indent=1, sort_keys=True))
    os.replace(tmp, path)


def mirror_bucket(client, bucket: str, dest: Path, locks: bool = False) -> dict[str, int]:
    root = dest / bucket
    root.mkdir(parents=True, exist_ok=True)
    index_path = root / "index.json"
    index: dict[str, dict] = json.loads(index_path.read_text()) if index_path.exists() else {}
    remote: dict[str, dict] = {}
    for page in client.get_paginator("list_objects_v2").paginate(Bucket=bucket):
        for o in page.get("Contents", []):
            remote[o["Key"]] = {"etag": o["ETag"].strip('"'), "size": o["Size"]}
    copied = deleted = 0
    for key, info in sorted(remote.items()):
        have = index.get(key)
        target = _local(root, key)
        if have and have["etag"] == info["etag"] and target.is_file() and target.stat().st_size == info["size"]:
            continue
        obj = client.get_object(Bucket=bucket, Key=key)
        target.parent.mkdir(parents=True, exist_ok=True)
        tmp = target.with_name(f".{target.name}.tmp")
        with tmp.open("wb") as f:
            for block in iter(lambda: obj["Body"].read(1 << 20), b""):
                f.write(block)
        os.replace(tmp, target)
        entry = {**info, "content_type": obj.get("ContentType") or "application/octet-stream"}
        if locks and obj.get("ObjectLockRetainUntilDate"):
            entry["lock_mode"] = obj.get("ObjectLockMode")
            entry["retain_until"] = obj["ObjectLockRetainUntilDate"].isoformat()
        index[key] = entry
        copied += 1
    for key in sorted(set(index) - set(remote)):
        _local(root, key).unlink(missing_ok=True)
        del index[key]
        deleted += 1
    _write_json(index_path, index)
    return {"objects": len(index), "bytes": sum(e["size"] for e in index.values()), "copied": copied,
            "deleted": deleted}


def mirror(client, buckets: dict[str, bool], dest: Path) -> dict[str, Any]:
    """{bucket: has Object Lock} → one pass over each; writes last-sync.json at the end."""
    dest.mkdir(parents=True, exist_ok=True)
    started = _now()
    out = {"started_at": started, "buckets": {b: mirror_bucket(client, b, dest, locks) for b, locks in buckets.items()}}
    out["finished_at"] = _now()
    _write_json(dest / "last-sync.json", out)
    return out


def restore(client, buckets: dict[str, bool], src: Path) -> dict[str, int]:
    """Puts every mirrored object back. The buckets must exist (init-store first)."""
    counts = {}
    now = datetime.now(UTC)
    for bucket in buckets:
        index = json.loads((src / bucket / "index.json").read_text())
        for key, e in sorted(index.items()):
            extra: dict[str, Any] = {}
            if e.get("retain_until") and datetime.fromisoformat(e["retain_until"]) > now:
                extra = {"ObjectLockMode": e.get("lock_mode") or "COMPLIANCE",
                         "ObjectLockRetainUntilDate": datetime.fromisoformat(e["retain_until"])}
            with _local(src / bucket, key).open("rb") as f:
                client.put_object(Bucket=bucket, Key=key, Body=f, ContentType=e["content_type"], **extra)
        counts[bucket] = len(index)
    return counts


def from_settings():
    from .settings import Settings
    from .store import s3_client

    s = Settings()
    client = s3_client(s.s3_endpoint, s.s3_region, s.s3_access_key_id, s.s3_secret_access_key)
    return client, {s.s3_bucket: False, s.s3_evidence_bucket: True}


def loop(dest: Path, every_s: int) -> None:
    """The backup service's main loop: a pass, then sleep until the next is due. A failed pass is retried
    in 5 minutes; last-sync.json keeps the last good one, so its age shows the failure."""
    client, buckets = from_settings()
    while True:
        t0 = time.monotonic()
        try:
            r = mirror(client, buckets, dest)
            print(json.dumps(r), flush=True)
            wait = every_s - (time.monotonic() - t0)
        except Exception as e:  # noqa: BLE001 - keep the loop alive; the age of last-sync.json alarms
            print(f"object backup failed: {type(e).__name__}: {e}", flush=True)
            wait = min(300, every_s)
        time.sleep(max(60.0, wait))
