"""`birdseye attestation import` and the attestation-status preflight check (Rscribe T8.12)."""

from __future__ import annotations

import json
import os
from datetime import UTC, date, datetime

import pytest

from birdseye import attestation, cli
from birdseye.host import Layout, OpError

NOW = datetime(2026, 12, 23, 12, tzinfo=UTC)
LIST = {"entries": {"2c8cdddfd5e03bfc": {"status": "REVOKED", "reason": "KEY_COMPROMISE"},
                    "C8966FCB2FBB0D7A": {"status": "SUSPENDED", "expires": "2027-06-01"}}}


@pytest.fixture
def layout(tmp_path):
    return Layout(tmp_path / "root")


def write(path, body=LIST, when: datetime | None = None):
    path.write_text(json.dumps(body) if not isinstance(body, str) else body)
    if when:
        os.utime(path, (when.timestamp(), when.timestamp()))
    return path


def test_no_list_is_a_warning_that_says_how_to_get_one(layout):
    [(name, level, detail)] = attestation.checks(layout, now=NOW)
    assert (name, level) == ("attestation-status", "warn")
    assert attestation.SOURCE in detail and "birdseye attestation import" in detail


def test_import_installs_the_list_with_its_listing_date_and_preflight_ages_it(layout, tmp_path):
    f = write(tmp_path / "status.json", when=datetime(2026, 12, 20, 8, tzinfo=UTC))
    said = []
    meta = attestation.import_status(layout, f, now=NOW, say=said.append)
    installed = json.loads(attestation.status_path(layout).read_text())
    assert installed == LIST, "installed as Google serves it, which the api reads"
    assert meta["entries"] == 2 and meta["listed_at"] == "2026-12-20T08:00:00+00:00"
    assert json.loads(attestation.meta_path(layout).read_text()) == meta
    assert oct(attestation.status_path(layout).stat().st_mode & 0o777) == "0o644"
    assert "2 entries" in said[0]
    assert attestation.checks(layout, now=NOW) == [("attestation-status", "ok", "2 entries, listed 3 days ago")]
    # A month and more on: warn, and say enrolment still uses it.
    [(_, level, detail)] = attestation.checks(layout, now=datetime(2027, 1, 25, tzinfo=UTC))
    assert level == "warn" and "35 days ago" in detail and "still uses" in detail
    # An explicit date wins over the file's time; an older list than the installed one is refused.
    with pytest.raises(OpError, match="newer"):
        attestation.import_status(layout, f, listed=date(2026, 12, 1), now=NOW, say=said.append)
    attestation.import_status(layout, f, listed=date(2026, 12, 22), now=NOW, say=said.append)
    assert attestation.read_meta(layout)["listed_at"].startswith("2026-12-22")


@pytest.mark.parametrize("body, why", [
    ("not json", "isn't JSON"),
    ({"items": []}, "no \"entries\""),
    ({"entries": {}}, "no entries"),
    ({"entries": {"xyz": {"status": "REVOKED"}}}, "hexadecimal"),
    ({"entries": {"ab": {"status": "OK"}}}, "status must be"),
])
def test_a_file_that_isnt_googles_list_is_refused_and_nothing_changes(layout, tmp_path, body, why):
    with pytest.raises(OpError, match=why):
        attestation.import_status(layout, write(tmp_path / "bad.json", body), now=NOW, say=print)
    assert not attestation.status_path(layout).exists()


def test_a_list_dated_in_the_future_is_refused(layout, tmp_path):
    with pytest.raises(OpError, match="future"):
        attestation.import_status(layout, write(tmp_path / "s.json"), listed=date(2027, 1, 1), now=NOW, say=print)


def test_the_cli_imports_and_reports(layout, tmp_path, capsys):
    f = write(tmp_path / "status.json", when=datetime(2026, 12, 22, tzinfo=UTC))
    assert cli.run(["attestation", "import", str(f), "--date", "2026-12-22"], layout, docker=None) == 0
    assert attestation.read_meta(layout)["listed_at"].startswith("2026-12-22")
    assert cli.run(["attestation", "status"], layout, docker=None) == 0
    assert "attestation-status" in capsys.readouterr().out
    with pytest.raises(OpError):
        cli.run(["attestation", "import"], layout, docker=None)
