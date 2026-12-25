"""The WAL archive scripts the appliance's Postgres calls (plan 6.3), run with plain sh. The full path,
base backup to promoted restore, is the restore drill (birdseye-restore-drill, results in evals/backup-drill)."""

import os
import subprocess
from pathlib import Path

REPO = Path(__file__).resolve().parents[3]
BACKUP = REPO / "deploy" / "appliance" / "backup"


def run(script: str, *args, archive: Path) -> int:
    env = {**os.environ, "FV_WAL_ARCHIVE_DIR": str(archive)}
    return subprocess.run(["sh", str(BACKUP / script), *map(str, args)], env=env, capture_output=True).returncode


def test_archive_then_restore_gives_back_the_same_segment(tmp_path):
    archive = tmp_path / "wal"
    archive.mkdir()
    seg = tmp_path / "000000010000000000000003"
    seg.write_bytes(os.urandom(4096) + bytes(16 * 1024))
    assert run("archive-wal.sh", seg, seg.name, archive=archive) == 0
    assert [p.name for p in archive.iterdir()] == [seg.name + ".gz"]   # no temp file left behind
    out = tmp_path / "RECOVERYXLOG"
    assert run("restore-wal.sh", seg.name, out, archive=archive) == 0
    assert out.read_bytes() == seg.read_bytes()


def test_archiving_never_overwrites(tmp_path):
    archive = tmp_path / "wal"
    archive.mkdir()
    seg = tmp_path / "000000010000000000000004"
    seg.write_bytes(b"first")
    assert run("archive-wal.sh", seg, seg.name, archive=archive) == 0
    assert run("archive-wal.sh", seg, seg.name, archive=archive) == 0     # a retry of the same segment is fine
    seg.write_bytes(b"different")
    assert run("archive-wal.sh", seg, seg.name, archive=archive) != 0     # different bytes are an error
    out = tmp_path / "out"
    assert run("restore-wal.sh", seg.name, out, archive=archive) == 0 and out.read_bytes() == b"first"


def test_missing_archive_or_segment_fails(tmp_path):
    seg = tmp_path / "000000010000000000000005"
    seg.write_bytes(b"x")
    assert run("archive-wal.sh", seg, seg.name, archive=tmp_path / "not-mounted") != 0
    assert run("restore-wal.sh", "00000002.history", tmp_path / "out", archive=tmp_path) != 0
