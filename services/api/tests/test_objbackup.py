"""Object-store backup (plan 6.3): the hourly mirror copies new and changed objects, drops deleted ones (so
retention's deletions reach the backup), keeps Object Lock dates, and puts everything back. Runs against the
SeaweedFS container the S3 tests use; skips without Docker."""

import json
import uuid
from datetime import UTC, datetime, timedelta

import pytest

from fieldvoice_api import objbackup
from fieldvoice_api.store import ensure_buckets


def _buckets(client) -> tuple[str, str]:
    tag = uuid.uuid4().hex[:8]
    a, e = f"bk-audio-{tag}", f"bk-evidence-{tag}"
    ensure_buckets(client, a, e)
    return a, e


def _get(client, bucket, key) -> bytes:
    return client.get_object(Bucket=bucket, Key=key)["Body"].read()


def test_mirror_copies_changes_drops_deletions_and_restores(seaweed, tmp_path):
    c = seaweed["client"]
    audio, evidence = _buckets(c)
    until = (datetime.now(UTC) + timedelta(days=2)).replace(microsecond=0)
    c.put_object(Bucket=audio, Key="org/1/s/a.opus", Body=b"one", ContentType="audio/ogg")
    c.put_object(Bucket=audio, Key="org/1/s/b.opus", Body=b"two" * 1000)
    c.put_object(Bucket=evidence, Key="audit-anchors/x.json", Body=b"{}", ContentType="application/json",
                 ObjectLockMode="COMPLIANCE", ObjectLockRetainUntilDate=until)
    buckets = {audio: False, evidence: True}

    first = objbackup.mirror(c, buckets, tmp_path)
    assert first["buckets"][audio] == {"objects": 2, "bytes": 3003, "copied": 2, "deleted": 0}
    assert (tmp_path / audio / "data/org/1/s/a.opus").read_bytes() == b"one"
    ev = json.loads((tmp_path / evidence / "index.json").read_text())["audit-anchors/x.json"]
    assert ev["lock_mode"] == "COMPLIANCE" and datetime.fromisoformat(ev["retain_until"]) == until
    assert json.loads((tmp_path / "last-sync.json").read_text())["finished_at"]

    # A second pass copies nothing; a change and a deletion (retention) are both carried over.
    assert objbackup.mirror(c, buckets, tmp_path)["buckets"][audio]["copied"] == 0
    c.put_object(Bucket=audio, Key="org/1/s/a.opus", Body=b"changed")
    c.delete_object(Bucket=audio, Key="org/1/s/b.opus")
    third = objbackup.mirror(c, buckets, tmp_path)["buckets"][audio]
    assert (third["copied"], third["deleted"], third["objects"]) == (1, 1, 1)
    assert (tmp_path / audio / "data/org/1/s/a.opus").read_bytes() == b"changed"
    assert not (tmp_path / audio / "data/org/1/s/b.opus").exists()

    # Restore into empty buckets: same bytes, content type and lock.
    ra, re_ = _buckets(c)
    for src, dst in ((audio, ra), (evidence, re_)):
        (tmp_path / src).rename(tmp_path / dst)
    assert objbackup.restore(c, {ra: False, re_: True}, tmp_path) == {ra: 1, re_: 1}
    assert _get(c, ra, "org/1/s/a.opus") == b"changed"
    head = c.head_object(Bucket=re_, Key="audit-anchors/x.json")
    assert head["ContentType"] == "application/json"
    assert head["ObjectLockMode"] == "COMPLIANCE" and head["ObjectLockRetainUntilDate"] == until


@pytest.mark.parametrize("key", ["../escape", "/abs", "a/../../b", ""])
def test_unsafe_keys_never_leave_the_mirror(tmp_path, key):
    with pytest.raises(ValueError):
        objbackup._local(tmp_path, key)
