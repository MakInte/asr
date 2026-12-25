"""The tamper-evident audit log (audit.py, migration 0010, `fieldvoice-admin audit-verify|audit-anchor`)."""

from __future__ import annotations

import psycopg
import pytest

from fieldvoice_api import admin
from fieldvoice_api.store import MemoryStore

from .conftest import Caller, mint, ulid


@pytest.fixture(scope="module")
def org_e(pg):
    """An org of its own, since these tests rewrite its chain."""
    org = admin.seed_org("org-e", "Org E", "kc-org-e", url=pg["migrate"])
    admin.require_dpop("org-e", False, url=pg["migrate"])
    return org


def events(superuser, org: str) -> list[tuple]:
    return superuser.execute("SELECT seq, actor, action, subject FROM app.audit_event WHERE org_id = %s ORDER BY seq",
                             (org,)).fetchall()


def test_changes_are_chained_and_verify(client, pg, superuser, org_e):
    worker = Caller(client, org="E")
    device = worker.enrol()
    # The same person, now a supervisor in Keycloak.
    r = client.get(f"/api/v1/sessions/{ulid()}",
                   headers={"Authorization": f"Bearer {mint(worker.sub, 'E', 'openid read', ('supervisor',))}"})
    assert r.status_code == 404, r.text
    got = events(superuser, org_e)
    assert [e[2] for e in got][:1] == ["org.require_dpop"] and got[0][1].startswith("admin:")
    assert ("device.registered", device) in [(e[2], e[3]) for e in got]
    assert "user.roles_changed" in [e[2] for e in got]
    assert [e[0] for e in got] == list(range(1, len(got) + 1))
    n, problems = admin.audit_verify("org-e", objects=MemoryStore(), url=pg["migrate"])
    assert (n, problems) == (len(got), [])


def test_nobody_can_update_or_delete_an_event(pg, org_e):
    with psycopg.connect(pg["app"]) as conn:
        with pytest.raises(psycopg.errors.InsufficientPrivilege), conn.transaction():
            conn.execute("SELECT set_config('app.org_id', %s, true)", (org_e,))
            conn.execute("UPDATE app.audit_event SET actor = 'x'")
    with psycopg.connect(pg["migrate"]) as conn:  # the owner too: the trigger
        for sql in ("UPDATE app.audit_event SET actor = 'x'", "DELETE FROM app.audit_event",
                    "TRUNCATE app.audit_event"):
            with pytest.raises(psycopg.errors.InsufficientPrivilege), conn.transaction():
                conn.execute("SET LOCAL ROLE fv_owner")
                conn.execute(sql)


def test_a_rewrite_or_a_removal_is_caught_by_the_chain_or_an_anchor(client, pg, superuser, org_e):
    Caller(client, org="E").enrol()
    store = MemoryStore()
    anchor = admin.audit_anchor("org-e", objects=store, lock_days=0, url=pg["migrate"])
    assert anchor["seq"] >= 2 and admin.audit_verify("org-e", objects=store, url=pg["migrate"])[1] == []

    # A superuser rewrites an old event's detail, with the trigger off.
    superuser.execute("ALTER TABLE app.audit_event DISABLE TRIGGER append_only")
    try:
        superuser.execute("UPDATE app.audit_event SET detail = '{\"on\": true}' WHERE org_id = %s AND seq = 1",
                          (org_e,))
        _, problems = admin.audit_verify("org-e", objects=store, url=pg["migrate"])
        assert problems and "event 1 was changed" in problems[0]
        superuser.execute("UPDATE app.audit_event SET detail = '{\"on\": false}' WHERE org_id = %s AND seq = 1",
                          (org_e,))
        assert admin.audit_verify("org-e", objects=store, url=pg["migrate"])[1] == []

        # Removing the newest events leaves a valid but shorter chain: only the anchor shows it.
        superuser.execute("DELETE FROM app.audit_event WHERE org_id = %s AND seq = %s", (org_e, anchor["seq"]))
        _, problems = admin.audit_verify("org-e", objects=store, url=pg["migrate"])
        assert problems == [f"anchor {anchor['seq']}: the chain no longer reaches it (events were removed)"]
    finally:
        superuser.execute("ALTER TABLE app.audit_event ENABLE TRIGGER append_only")


def test_admin_cli_exit_codes(pg, org_e, monkeypatch, capsys):
    monkeypatch.setenv("FV_MIGRATE_DATABASE_URL", pg["migrate"])
    monkeypatch.setattr(admin, "_objects", lambda objects=None: MemoryStore())
    assert admin.main(["audit-verify", "org-e"]) in (0, 1)  # the previous test may have left it broken
    assert admin.main(["audit-verify"]) == 2
