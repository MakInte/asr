"""Expand/contract migrations (plan 6.2): version N-1's code must run on version N's schema.

`birdseye upgrade` migrates while the old api is still up, and rolls back by swapping image tags without
undoing the schema (migrations are forward-only). So a migration may only **expand**: add tables, nullable
columns or columns with defaults, indexes, functions, looser constraints. Anything the old code would trip
on is a **contract** step:

* DROP TABLE / VIEW / FUNCTION / COLUMN, RENAME, ALTER COLUMN … TYPE, SET NOT NULL,
* ADD COLUMN … NOT NULL without a DEFAULT.

A contract step goes in a migration of its own, in a later release than the expand step whose code stopped
using the old shape, and says so in its docstring:

    Contract-after: 0041 (the release that stopped reading report.legacy_text)

Migrations up to BASELINE predate the first appliance release and are not checked.
"""

from __future__ import annotations

import re
from pathlib import Path

import pytest

VERSIONS = Path(__file__).resolve().parents[1] / "src" / "fieldvoice_api" / "migrations" / "versions"
BASELINE = "0036"

CONTRACT = [
    (re.compile(r"\bDROP\s+(TABLE|VIEW|MATERIALIZED\s+VIEW|FUNCTION|TYPE|SCHEMA)\b", re.I), "drops an object"),
    (re.compile(r"\bDROP\s+COLUMN\b", re.I), "drops a column"),
    (re.compile(r"\bRENAME\b", re.I), "renames"),
    (re.compile(r"\bALTER\s+COLUMN\s+\w+\s+(SET\s+DATA\s+)?TYPE\b", re.I), "changes a column type"),
    (re.compile(r"\bSET\s+NOT\s+NULL\b", re.I), "makes a column NOT NULL"),
    (re.compile(r"\bADD\s+COLUMN\s+(IF\s+NOT\s+EXISTS\s+)?\w+\s+[^,;]*\bNOT\s+NULL\b(?![^,;]*\bDEFAULT\b)", re.I),
     "adds a NOT NULL column without a default"),
]
# Recreating a trigger or a policy (DROP … IF EXISTS then CREATE) is how they are replaced; not a contract.
ALLOWED = re.compile(r"\bDROP\s+(TRIGGER|POLICY|INDEX)\b", re.I)


def contract_steps(source: str) -> list[str]:
    body = re.sub(r"--[^\n]*", "", source)
    body = re.sub(r'^\s*""".*?"""', "", body, count=1, flags=re.S)   # the docstring may mention anything
    body = ALLOWED.sub("", body)
    return [why for rx, why in CONTRACT if rx.search(body)]


def migrations() -> list[Path]:
    return sorted(p for p in VERSIONS.glob("[0-9][0-9][0-9][0-9]_*.py") if p.name[:4] > BASELINE)


@pytest.mark.parametrize("path", migrations(), ids=lambda p: p.name)
def test_a_migration_only_expands_unless_it_says_which_release_it_contracts_after(path):
    source = path.read_text()
    steps = contract_steps(source)
    if not steps:
        return
    m = re.search(r"Contract-after:\s*(\d{4})\b", source)
    assert m, f"{path.name} {', '.join(steps)}: an expand-only migration can't; mark it Contract-after: NNNN"
    assert m[1] < path.name[:4], f"{path.name}: Contract-after must name an earlier migration"


def test_the_rule_catches_contract_steps():
    assert contract_steps('"""doc: DROP TABLE x"""\nSQL = "CREATE TABLE app.t (id int)"') == []
    assert contract_steps('SQL = "ALTER TABLE app.t ADD COLUMN n int NOT NULL DEFAULT 0"') == []
    assert contract_steps('SQL = "DROP TRIGGER IF EXISTS t ON app.t; DROP POLICY p ON app.t"') == []
    assert contract_steps('SQL = "ALTER TABLE app.t ADD COLUMN n int NOT NULL"') == [
        "adds a NOT NULL column without a default"]
    assert contract_steps('SQL = "ALTER TABLE app.t DROP COLUMN n"') == ["drops a column"]
    assert contract_steps('SQL = "ALTER TABLE app.t RENAME COLUMN a TO b"') == ["renames"]
    assert contract_steps('SQL = "ALTER TABLE app.t ALTER COLUMN a TYPE bigint"') == ["changes a column type"]
    assert contract_steps('SQL = "ALTER TABLE app.t ALTER COLUMN a SET NOT NULL"') == ["makes a column NOT NULL"]
    assert contract_steps('SQL = "DROP FUNCTION app.f()"') == ["drops an object"]


def test_the_baseline_is_the_newest_migration_of_the_first_release_or_older():
    """Raising BASELINE past a migration would exempt it: only move it when a release is cut."""
    assert BASELINE <= max(p.name[:4] for p in VERSIONS.glob("[0-9][0-9][0-9][0-9]_*.py"))


def test_migrate_waits_for_a_migrate_already_running(pg):
    """Plan 6.1: an upgrade's migrate never runs alongside another; the second waits, then has nothing to do."""
    import threading

    import psycopg

    from fieldvoice_api import admin

    with psycopg.connect(pg["migrate"]) as holder:
        holder.execute("SELECT pg_advisory_lock(hashtext('fieldvoice:migrate'))")
        done = threading.Event()
        t = threading.Thread(target=lambda: (admin.migrate(pg["migrate"]), done.set()), daemon=True)
        t.start()
        assert not done.wait(2), "migrate ran while another held the lock"
        holder.execute("SELECT pg_advisory_unlock(hashtext('fieldvoice:migrate'))")
        assert done.wait(60)
    t.join()
