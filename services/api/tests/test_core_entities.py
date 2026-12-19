"""Core entities (plan phase 1.1–1.2, migration 0020): constraints, RLS rules beyond tenant isolation, and
the asset hierarchy. Tenant isolation for every new table is checked by test_rls.py from the catalog."""

from __future__ import annotations

import hashlib
import uuid
from contextlib import contextmanager

import psycopg
import pytest

from fieldvoice_api import admin
from fieldvoice_api.assets import OPEN_FAULTS_UNDER_SQL, OPEN_STATUSES
from fieldvoice_api.db import SET_CTX_SQL

SHA = hashlib.sha256(b"x").digest()


@pytest.fixture(scope="module")
def org(pg):
    org_id = admin.seed_org("org-g", "Org G", "kc-org-g", url=pg["migrate"])
    with psycopg.connect(pg["super"], autocommit=True) as su:
        user = su.execute("INSERT INTO app.app_user (org_id, kc_sub, display_name) VALUES (%s, 'g-1', 'G One') "
                          "RETURNING id", (org_id,)).fetchone()[0]
    return {"id": uuid.UUID(str(org_id)), "user": user}


@pytest.fixture
def su(pg):
    with psycopg.connect(pg["super"], autocommit=True) as conn:
        yield conn


@contextmanager
def as_app(pg, org, roles=("field_worker",), user=None):
    with psycopg.connect(pg["app"]) as conn, conn.transaction():
        conn.execute(SET_CTX_SQL, (str(org["id"]), str(user or org["user"]), ",".join(roles), "test"))
        yield conn


def asset(su, org, type_, ext, parent=None, source="gis"):
    return su.execute("INSERT INTO app.asset (org_id, source, external_id, asset_type, parent_id) "
                      "VALUES (%s, %s, %s, %s, %s) RETURNING id", (org["id"], source, ext, type_, parent)).fetchone()[0]


def fault(su, org, asset_id, status="reported"):
    fid = su.execute("INSERT INTO app.hazard_flag (org_id, hazard_type, severity, geom, identified_by, asset_id) "
                     "VALUES (%s, 'tree_on_line', 'high', 'SRID=4326;POINT(-90 40)', %s, %s) RETURNING id",
                     (org["id"], org["user"], asset_id)).fetchone()[0]
    if status != "reported":
        su.execute("UPDATE app.hazard_flag SET status = %s WHERE id = %s", (status, fid))
    return fid


def test_every_open_fault_on_a_circuit_includes_its_spans_and_poles(pg, org, su):
    tag = uuid.uuid4().hex[:8]
    sub = asset(su, org, "substation", f"SUB-{tag}")
    c1 = asset(su, org, "circuit", f"C1-{tag}", sub)
    c2 = asset(su, org, "circuit", f"C2-{tag}", sub)
    span = asset(su, org, "span", f"SP-{tag}", c1)
    pole = asset(su, org, "pole", f"P-{tag}", span)
    on_circuit, on_span, on_pole = fault(su, org, c1), fault(su, org, span, "in_progress"), fault(su, org, pole)
    fault(su, org, pole, "verified")       # closed out
    fault(su, org, pole, "cancelled")
    fault(su, org, c2)                     # another circuit
    with as_app(pg, org) as conn:
        rows = conn.execute(OPEN_FAULTS_UNDER_SQL, (c1, OPEN_STATUSES)).fetchall()
        assert [(r[0], r[5]) for r in rows] == [(on_circuit, 0), (on_span, 1), (on_pole, 2)]
        assert len(conn.execute(OPEN_FAULTS_UNDER_SQL, (sub, OPEN_STATUSES)).fetchall()) == 4


def test_the_hierarchy_walk_survives_a_cycle(pg, org, su):
    tag = uuid.uuid4().hex[:8]
    a = asset(su, org, "span", f"A-{tag}")
    b = asset(su, org, "span", f"B-{tag}", a)
    su.execute("UPDATE app.asset SET parent_id = %s WHERE id = %s", (b, a))   # a bad import
    with as_app(pg, org) as conn:
        assert sorted(r[0] for r in conn.execute("SELECT id FROM app.asset_subtree(%s)", (a,))) == sorted([a, b])


def test_a_reimport_key_is_unique_per_source(org, su):
    tag = uuid.uuid4().hex[:8]
    asset(su, org, "pole", f"P-{tag}", source="gis")
    asset(su, org, "pole", f"P-{tag}", source="osm")  # the same id from another source is another asset
    with pytest.raises(psycopg.errors.UniqueViolation):
        asset(su, org, "pole", f"P-{tag}", source="gis")


def test_restricted_critical_loads_are_hidden_from_field_roles(pg, org, su):
    for name, restricted in (("General Hospital", False), ("Home oxygen, 12 Elm", True)):
        su.execute("INSERT INTO app.critical_load (org_id, category, name, geom, restricted, source, source_date, "
                   "external_id) VALUES (%s, 'hospital', %s, 'SRID=4326;POINT(-90 40)', %s, 'test', '2026-12-01', %s)",
                   (org["id"], name, restricted, uuid.uuid4().hex))
    seen = {}
    for role in ("field_worker", "supervisor", "admin", "auditor"):
        with as_app(pg, org, roles=(role,)) as conn:
            seen[role] = {r[0] for r in conn.execute("SELECT name FROM app.critical_load")}
    assert "Home oxygen, 12 Elm" not in seen["field_worker"] and "General Hospital" in seen["field_worker"]
    assert all("Home oxygen, 12 Elm" in seen[r] for r in ("supervisor", "admin", "auditor"))


def test_sign_offs_and_revisions_cannot_be_changed(pg, org, su):
    flag = fault(su, org, None)
    with as_app(pg, org) as conn:
        sid = conn.execute("INSERT INTO app.sign_off (org_id, kind, flag_id, signer, signer_name, request_sha256, geom) "
                           "VALUES (%s, 'safe_to_reenergize', %s, %s, 'G One', %s, 'SRID=4326;POINT(-90 40)') RETURNING id",
                           (org["id"], flag, org["user"], SHA)).fetchone()[0]
        conn.execute("INSERT INTO app.entity_revision (org_id, entity, entity_id, version, actor, changes) "
                     "VALUES (%s, 'work_order', 'wo_x', 1, %s, '{}')", (org["id"], org["user"]))
    for sql in ("UPDATE app.sign_off SET signer_name = 'someone else' WHERE id = %s",
                "DELETE FROM app.sign_off WHERE id = %s",
                "UPDATE app.entity_revision SET changes = '{}' WHERE entity_id = %s"):
        with pytest.raises(psycopg.errors.InsufficientPrivilege), as_app(pg, org) as conn:
            conn.execute(sql, (sid,))


def test_a_user_is_in_one_crew_at_a_time(pg, org, su):
    crews = [su.execute("INSERT INTO app.crew (org_id, name) VALUES (%s, %s) RETURNING id",
                        (org["id"], f"Crew {i}")).fetchone()[0] for i in (1, 2)]
    su.execute("INSERT INTO app.crew_member (org_id, crew_id, user_id) VALUES (%s, %s, %s)",
               (org["id"], crews[0], org["user"]))
    with pytest.raises(psycopg.errors.UniqueViolation):
        su.execute("INSERT INTO app.crew_member (org_id, crew_id, user_id) VALUES (%s, %s, %s)",
                   (org["id"], crews[1], org["user"]))
    su.execute("UPDATE app.crew_member SET left_at = now() WHERE crew_id = %s", (crews[0],))
    su.execute("INSERT INTO app.crew_member (org_id, crew_id, user_id) VALUES (%s, %s, %s)",
               (org["id"], crews[1], org["user"]))


def test_an_assigned_work_order_needs_a_crew_and_a_closed_storm_an_end(org, su):
    with pytest.raises(psycopg.errors.CheckViolation):
        su.execute("INSERT INTO app.work_order (org_id, status, created_by) VALUES (%s, 'assigned', %s)",
                   (org["id"], org["user"]))
    with pytest.raises(psycopg.errors.CheckViolation):
        su.execute("INSERT INTO app.storm_event (org_id, name, status) VALUES (%s, 'Ice storm', 'closed')",
                   (org["id"],))


def test_faults_carry_the_seam_for_an_outside_system(org, su):
    fid = fault(su, org, None)
    assert su.execute("SELECT source, external_ref FROM app.hazard_flag WHERE id = %s", (fid,)).fetchone() == \
        ("birdseye", None)
