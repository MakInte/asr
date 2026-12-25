"""Cross-tenant isolation in the database itself, driven by the catalog (09 §9.1, 11 §3.7)."""

from __future__ import annotations

import base64
import json
import time
import uuid
from contextlib import contextmanager

import psycopg
import pytest
from fastapi.testclient import TestClient

from fieldvoice_api import admin
from fieldvoice_api.auth import StaticKeySource
from fieldvoice_api.db import SET_CTX_SQL
from fieldvoice_api.main import create_app

from .conftest import Caller, flac, jwks, make_settings, manifest, photo_put, ulid
from .test_api import events_ndjson, finalize, open_session, put_chunk, put_events

TENANT_TABLES_SQL = """
SELECT c.relname, c.relrowsecurity, c.relforcerowsecurity
FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
JOIN pg_attribute a ON a.attrelid = c.oid AND a.attname = 'org_id' AND NOT a.attisdropped
WHERE n.nspname = 'app' AND c.relkind IN ('r','p') ORDER BY 1"""


def tenant_tables(conn) -> list[str]:
    return [r[0] for r in conn.execute(TENANT_TABLES_SQL).fetchall()]


@contextmanager
def tx(conn, org=None, user=None, roles=("supervisor",)):
    with conn.transaction():
        conn.execute(SET_CTX_SQL, (str(org or ""), str(user or ""), ",".join(roles), "test"))
        yield conn


@pytest.fixture(scope="module")
def seeded(client, stub_client, pg, tmp_path_factory):
    """At least one row in every tenant table for both orgs, written through the API (the upload key, which
    the API only reads, through the admin CLI)."""
    out = {}
    keys = tmp_path_factory.mktemp("upload-keys")
    for org in ("A", "B"):
        admin.create_upload_key(f"org-{org.lower()}", str(keys / f"{org}.pem"), url=pg["migrate"])
        c = Caller(client, org=org)
        device = c.enrol()
        sid, opened, _ = open_session(c, device=device)
        put_chunk(c, sid, 1, flac(org))
        put_events(c, sid, 1, events_ndjson())
        m = manifest(opened, [flac(org)], events_ndjson())  # device_seal: a sealed, finalized session
        m["seal"] = {"seq": 1, "prev_sha256": None, "sealed_utc_ms": m["created_utc_ms"] + 60_000}
        assert finalize(c, sid, m).status_code == 200
        body = b'{"t_mono_ns":5,"boot":1,"lat":41.9,"lon":-87.6,"provider":"gps","tier":"raw"}\n'
        from .conftest import digest
        r = client.put(f"/api/v1/devices/{device}/trail/{ulid()}", content=body,
                       headers={**c.upload, "Repr-Digest": digest(body), "Content-Type": "application/x-ndjson"})
        assert r.status_code == 201, r.text
        # report, report_revision, session_result: a stub result on an urgent session, then a confirmation
        s = Caller(stub_client, org=org)
        sid, _, _ = open_session(s, urgent=True)
        rpt = stub_client.get(f"/api/v1/sessions/{sid}/result", headers={**s.read, "X-Stub-Fixture": "hazard-pin"})
        rpt = rpt.json()["reports"][0]
        r = stub_client.post(f"/api/v1/reports/{rpt['id']}/confirmations", headers={**s.read, "If-Match": f'"{rpt["version"]}"'},
                             json={"action": "confirm", "channel": "voice"})
        assert r.status_code == 200, r.text
        r = client.post("/api/v1/support/tickets", headers=c.read, json={  # support_ticket (T6.21)
            "description": "uploads stuck", "app_version": "0.1.0", "os_version": "35", "logs": [],
            "queue": {"sessions_pending": 0, "chunks_pending": 0, "revisions_pending": 0, "metrics_pending": 0}})
        assert r.status_code == 201, r.text
        # hazard_flag and hazard_flag_revision (T6.6), then a move so both tables have changed rows
        r = client.post("/api/v1/hazard-flags", headers=c.read, json={
            "hazard_type": "flooding", "severity": "low", "point": {"type": "Point", "coordinates": [-100.5, 35.5]},
            "confirm_new": True})
        assert r.status_code == 201, r.text
        r = photo_put(c, device, flag_id=r.json()["id"], where=(-100.5, 35.5))   # photo (3.4)
        assert r.status_code == 201, r.text
        r = client.post("/api/v1/data-imports", headers=Caller(client, org=org, roles=("admin",)).read, json={
            "kind": "assets", "source": "gis", "filename": "a.csv",   # data_import (1.3)
            "mapping": {"external_id": "ID", "asset_type_value": "pole", "lat": "Y", "lon": "X"}})
        assert r.status_code == 201, r.text
        r = client.put("/api/v1/setup/lists/damage_code/D1", headers=Caller(client, org=org, roles=("admin",)).read,
                       json={"name": "Broken crossarm"})   # code_list_item (1.6)
        assert r.status_code == 200, r.text
        # work_function, territory, user_access (0.5); config_key, config_layer (0.6) through the admin CLI
        slug = f"org-{org.lower()}"
        admin.add_work_function(slug, "line", "Line crew", url=pg["migrate"])
        admin.add_territory(slug, "Everywhere", {"type": "Polygon", "coordinates": [
            [[-179, -89], [179, -89], [179, 89], [-179, 89], [-179, -89]]]}, url=pg["migrate"])
        admin.set_access(slug, c.sub, ["line"], None, url=pg["migrate"])
        pem = str(keys / f"{org}-config.pem")
        admin.add_config_key(slug, json.dumps(admin.config_keygen(pem)), url=pg["migrate"])
        admin.config_import(slug, admin.config_sign(pem, slug, "tenant", "", int(time.time()),
                                                    {"alert_radius_mi": 2}, url=pg["migrate"]), url=pg["migrate"])
        out[org] = uuid.UUID(pg["orgs"][org])
        seed_core_entities(pg, out[org], c.sub)  # 0020: no API writes these yet
    return out


def seed_core_entities(pg, org, kc_sub):
    """One row in each phase 1.1 table, written as the superuser until the APIs that write them exist."""
    with psycopg.connect(pg["super"], autocommit=True) as su:
        q = lambda sql, *a: su.execute(sql, (org, *a)).fetchone()  # noqa: E731
        user = su.execute("SELECT id FROM app.app_user WHERE org_id = %s AND kc_sub = %s", (org, kc_sub)).fetchone()[0]
        flag = su.execute("SELECT id FROM app.hazard_flag WHERE org_id = %s LIMIT 1", (org,)).fetchone()[0]
        report = su.execute("SELECT id FROM app.report WHERE org_id = %s LIMIT 1", (org,)).fetchone()[0]
        storm = q("INSERT INTO app.storm_event (org_id, name) VALUES (%s, 'Ice storm') RETURNING id")[0]
        circuit = q("INSERT INTO app.asset (org_id, source, external_id, asset_type, geom) "
                    "VALUES (%s, 'gis', %s, 'circuit', 'SRID=4326;POINT(-90 40)') RETURNING id", f"C-{uuid.uuid4()}")[0]
        crew = q("INSERT INTO app.crew (org_id, name, storm_event_id) VALUES (%s, 'Crew 1', %s) RETURNING id", storm)[0]
        q("INSERT INTO app.crew_member (org_id, crew_id, user_id) VALUES (%s, %s, %s) RETURNING 1", crew, user)
        wo = q("INSERT INTO app.work_order (org_id, storm_event_id, crew_id, status, created_by) "
               "VALUES (%s, %s, %s, 'assigned', %s) RETURNING id", storm, crew, user)[0]
        q("INSERT INTO app.work_order_flag (org_id, work_order_id, flag_id) VALUES (%s, %s, %s) RETURNING 1", wo, flag)
        q("INSERT INTO app.patrol_zone (org_id, storm_event_id, name, geom, created_by) VALUES (%s, %s, 'Zone 1', "
          "'SRID=4326;MULTIPOLYGON(((-91 39,-89 39,-89 41,-91 41,-91 39)))', %s) RETURNING 1", storm, user)
        q("INSERT INTO app.crew_alert (org_id, alert_type, geom, created_by, expires_at) "
          "VALUES (%s, 'roadblock', 'SRID=4326;POINT(-90 40)', %s, now() + interval '12 hours') RETURNING 1", user)
        guide = q("INSERT INTO app.guide (org_id, title, current_version) VALUES (%s, 'Pole set', 1) RETURNING id")[0]
        q("INSERT INTO app.guide_version (org_id, guide_id, version, object_key, sha256, size, content_type) "
          "VALUES (%s, %s, 1, 'guides/x', %s, 1, 'application/pdf') RETURNING 1", guide, bytes(32))
        q("INSERT INTO app.template (org_id, code, version, kind, name, body) "
          "VALUES (%s, 'safe_to_reenergize', 1, 'checklist', 'Safe to re-energize', "
          "'{\"items\": [{\"id\": \"crew_clear\", \"text\": \"Crew clear\", \"kind\": \"check\"}]}') "
          "ON CONFLICT DO NOTHING RETURNING 1")
        q("INSERT INTO app.material_item (org_id, code, name, unit) VALUES (%s, 'POLE-40-3', '40 ft class 3 pole', "
          "'each') ON CONFLICT DO NOTHING RETURNING 1")
        q("INSERT INTO app.sign_off (org_id, kind, work_order_id, template_code, template_version, signer, "
          "signer_name, request_sha256, geom) VALUES (%s, 'safe_to_reenergize', %s, 'safe_to_reenergize', 1, %s, 'A', %s, "
          "'SRID=4326;POINT(-90 40)') "
          "RETURNING 1", wo, user, bytes(32))
        q("INSERT INTO app.critical_load (org_id, category, name, geom, source, source_date, external_id) VALUES "
          "(%s, 'hospital', 'General', 'SRID=4326;POINT(-90 40)', 'test', '2026-12-01', %s) RETURNING 1", f"H-{uuid.uuid4()}")
        q("INSERT INTO app.customer_count (org_id, asset_id, customers, as_of, source) "
          "VALUES (%s, %s, 1200, '2026-12-01', 'cis') RETURNING 1", circuit)
        q("INSERT INTO app.entity_revision (org_id, entity, entity_id, version, actor, changes) "
          "VALUES (%s, 'work_order', %s, 1, %s, '{}') RETURNING 1", wo, user)
        # Mutual aid (0030): an enrolment code and a guest account
        territory = su.execute("SELECT id FROM app.territory WHERE org_id = %s LIMIT 1", (org,)).fetchone()[0]
        code = q("INSERT INTO app.enrolment_code (org_id, code_sha256, storm_event_id, territory_id, guest_hours, "
                 "max_uses, expires_at, created_by) VALUES (%s, %s, %s, %s, 72, 5, now() + interval '1 day', %s) "
                 "RETURNING id", uuid.uuid4().bytes * 2, storm, territory, user)[0]
        q("INSERT INTO app.guest_account (org_id, user_id, code_id, kc_user_id, username, company, expires_at) "
          "VALUES (%s, %s, %s, 'kc-guest', %s, 'Co-op', now() + interval '1 day') ON CONFLICT DO NOTHING RETURNING 1",
          user, code, f"guest-{uuid.uuid4().hex[:8]}")
        # The speech pipeline (0025) and the accuracy loop (0026), on one of the org's sessions
        sid = su.execute("SELECT id FROM app.session WHERE org_id = %s LIMIT 1", (org,)).fetchone()[0]
        q("INSERT INTO app.session_transcript (org_id, session_id, engine, body, text, audio_ms) VALUES "
          "(%s, %s, 'test', '{}', 'pole down', 1000) ON CONFLICT DO NOTHING RETURNING 1", sid)
        q("INSERT INTO app.pipeline_run (org_id, session_id, stage, engine, elapsed_ms, ok) "
          "VALUES (%s, %s, 'stt', 'test', 5, true) RETURNING 1", sid)
        q("INSERT INTO app.transcript_correction (org_id, session_id, engine, machine, corrected, corrected_by) "
          "VALUES (%s, %s, 'test', 'pole town', 'pole down', %s) ON CONFLICT DO NOTHING RETURNING 1", sid, user)
        # The scouter's check of the transcript (0039)
        q("INSERT INTO app.session_verification (org_id, session_id, user_id, due_at) VALUES "
          "(%s, %s, %s, now() + interval '1 hour') ON CONFLICT DO NOTHING RETURNING 1", sid, user)
        q("INSERT INTO app.boost_term (org_id, term, source) VALUES (%s, 'crossarm', 'manual') "
          "ON CONFLICT DO NOTHING RETURNING 1")
        q("INSERT INTO app.accuracy_report (org_id, period_start, period_end, engine, sessions, ref_words, errors, wer) "
          "VALUES (%s, now() - interval '7 days', now(), %s, 1, 2, 1, 0.5) RETURNING 1", f"test-{uuid.uuid4()}")
        # Weather overlays (0031): one imported layer and its feature
        wx = q("INSERT INTO app.weather_layer (org_id, name, kind, source, issued_at, feature_count, created_by) "
               "VALUES (%s, 'Wind', 'wind', 'nws', now(), 1, %s) RETURNING id", user)[0]
        q("INSERT INTO app.weather_feature (org_id, layer_id, n, geom) VALUES (%s, %s, 0, 'SRID=4326;POINT(-90 40)') "
          "RETURNING 1", wx)
        # Weather pull (0049): what to pull
        q("INSERT INTO app.weather_pull_config (org_id, nws_areas) VALUES (%s, '{KS}') "
          "ON CONFLICT (org_id) DO UPDATE SET nws_areas = '{KS}' RETURNING 1")
        q("INSERT INTO app.nws_zone (org_id, id, geom) VALUES (%s, 'KSZ025', 'SRID=4326;POINT(-95 39.6)') "
          "ON CONFLICT DO NOTHING RETURNING 1")
        # Public data (0050)
        q("INSERT INTO app.public_county (org_id, geoid, state, name, geom, vintage) VALUES "
          "(%s, '20177', 'KS', 'Shawnee', 'SRID=4326;POINT(-95.7 39.05)', 2023) ON CONFLICT DO NOTHING RETURNING 1")
        q("INSERT INTO app.public_block (org_id, geoid, county_geoid, geom, housing_units, population, vintage) "
          "VALUES (%s, '201770001001000', '20177', 'SRID=4326;POINT(-95.7 39.05)', 3, 7, 2020) "
          "ON CONFLICT DO NOTHING RETURNING 1")
        q("INSERT INTO app.eia_utility (org_id, year, utility_number, state, part, name, total) "
          "VALUES (%s, 2025, 1, 'KS', 'A', 'Test Electric', 10) ON CONFLICT DO NOTHING RETURNING 1")
        q("INSERT INTO app.eia_service_county (org_id, year, utility_number, state, county) "
          "VALUES (%s, 2025, 1, 'KS', 'Shawnee') ON CONFLICT DO NOTHING RETURNING 1")
        q("INSERT INTO app.outage_history (org_id, county_geoid, month, customer_hours, peak_out, runs_out) "
          "VALUES (%s, '20177', '2025-06-01', 12.5, 40, 3) ON CONFLICT DO NOTHING RETURNING 1")
        # GIS keys (0033)
        q("INSERT INTO app.gis_key (org_id, user_id, name, key_hash, prefix, expires_at) "
          "VALUES (%s, %s, 'ArcGIS Pro', %s, 'fvk_test', now() + interval '1 day') RETURNING 1",
          user, uuid.uuid4().bytes * 2)
        # Audit anchoring (0034)
        # (the next free seq and day: the test database may be reused, and these tables are append-only)
        q("INSERT INTO app.audit_checkpoint (org_id, seq, first_seq, last_seq, head_hash, merkle_root, prev_hash, "
          "hash, at) SELECT o, n, n, n, h, h, h, h, now() FROM (SELECT o, h, (SELECT coalesce(max(seq), 0) + 1 "
          "FROM app.audit_checkpoint WHERE org_id = o) AS n FROM (SELECT %s::uuid AS o, %s::bytea AS h) x) y "
          "RETURNING 1", bytes(32))
        q("INSERT INTO app.audit_anchor_file (org_id, day, jws, checkpoints) SELECT o, current_date - "
          "(SELECT count(*) FROM app.audit_anchor_file WHERE org_id = o)::int, 'a.b.c', 1 "
          "FROM (SELECT %s::uuid AS o) x RETURNING 1")
        q("INSERT INTO app.siem_cursor (org_id, last_seq) VALUES (%s, 0) ON CONFLICT (org_id) DO UPDATE SET at = now() "
          "RETURNING 1")
        # Break-glass and retention (0035)
        q("INSERT INTO app.break_glass (org_id, id, requested_by, role, reason, minutes) "
          "VALUES (%s, %s, %s, 'admin', 'storm night, admin away', 30) RETURNING 1", f"bg_{uuid.uuid4().hex[:20]}", user)
        q("INSERT INTO app.retention_rule (org_id, data_type, days, updated_by) VALUES (%s, 'trail', 365, %s) "
          "ON CONFLICT (org_id, data_type) DO UPDATE SET updated_at = now() RETURNING 1", user)
        q("INSERT INTO app.legal_hold (org_id, id, scope, subject, reason, set_by) "
          "VALUES (%s, %s, 'work_order', %s, 'claim 42', %s) RETURNING 1", f"lh_{uuid.uuid4().hex[:20]}", wo, user)
        q("INSERT INTO app.retention_run (org_id, id, data_type, days, cutoff, started_at, finished_at, deleted, held, "
          "failed, more, items_sha256, verified) VALUES (%s, %s, 'trail', 365, now(), now(), now(), 0, 0, 0, false, "
          "%s, true) RETURNING 1", f"rr_{uuid.uuid4().hex[:20]}", bytes(32))
        # Storm drills (0036)
        q("INSERT INTO app.drill (org_id, id, storm_event_id, scenario, scenario_sha256, cast_users, created_by) "
          "VALUES (%s, %s, %s, '{\"name\": \"Seed drill\", \"calls\": []}', %s, '{}', %s) RETURNING 1",
          f"drl_{uuid.uuid4().hex[:20]}", storm, bytes(32), user)
        # Web keys (0037): a browser's DPoP key thumbprint
        q("INSERT INTO app.web_key (org_id, user_id, jkt, label) VALUES (%s, %s, %s, 'Chrome on desk 4') "
          "RETURNING 1", user, base64.urlsafe_b64encode(uuid.uuid4().bytes * 2).decode().rstrip("="))
        # Scouter state (0040): where the scouter stands, and its history
        q("INSERT INTO app.scouter_state (org_id, user_id, state, since, source) VALUES (%s, %s, 'available', now(), "
          "'device') ON CONFLICT (org_id, user_id) DO UPDATE SET updated_at = now() RETURNING 1", user)
        q("INSERT INTO app.scouter_state_event (org_id, user_id, at, state, source) VALUES (%s, %s, now(), "
          "'available', 'device') RETURNING 1", user)
        # The live feed (0041): an item, and a user's saved filter
        q("INSERT INTO app.feed_item (org_id, seq, type, user_id, headline) "
          "VALUES (%s, %s, 'fault_filed', %s, 'Fault filed') RETURNING 1",   # far above any event seq
          10 ** 15 + uuid.uuid4().int % 10 ** 9, user)
        q("INSERT INTO app.feed_filter (org_id, user_id, name, rule) VALUES (%s, %s, %s, '{}') RETURNING 1",
          user, f"seed {uuid.uuid4().hex[:8]}")
        # Dispatch messages (0042): one message to the user, and their receipt
        msg = q("INSERT INTO app.dispatch_message (org_id, from_user, to_users, text, text_sha256) "
                "VALUES (%s, %s, ARRAY[%s::uuid], 'Check Elm', %s) RETURNING id", user, user, bytes(32))[0]
        q("INSERT INTO app.message_receipt (org_id, message_id, user_id) VALUES (%s, %s, %s) RETURNING 1",
          msg, user)
        # Recommendations (0043): one candidate list
        q("INSERT INTO app.recommendation (org_id, kind, subject_id, body) VALUES (%s, 'candidates', %s, '{}') "
          "RETURNING 1", f"flt_{uuid.uuid4().hex}")
        # Fault links and groups (0044): a second fault, a related link to it, and a group led by the first
        other = q("INSERT INTO app.hazard_flag (org_id, hazard_type, severity, geom, identified_by) "
                  "VALUES (%s, 'flooding', 'low', 'SRID=4326;POINT(-100.5 35.5)', %s) RETURNING id", user)[0]
        q("INSERT INTO app.fault_link (org_id, a, b, kind, state) VALUES (%s, %s, %s, 'related', 'suggested') "
          "RETURNING 1", *sorted((flag, other)))
        q("INSERT INTO app.fault_group (org_id, primary_flag_id, state) VALUES (%s, %s, 'auto') ON CONFLICT DO NOTHING RETURNING 1", flag)
        # Embeddings (0045): one report vector
        q("INSERT INTO app.text_embedding (org_id, owner_kind, owner_id, model, dim, vec, content_sha256) "
          "VALUES (%s, 'report', %s, 'seed', 1024, %s::vector, %s) RETURNING 1",
          f"rpt_{uuid.uuid4().hex}", "[" + ",".join(["0.03125"] * 1024) + "]", bytes(32))
        # Protocol retrieval (0046): a chunk of the seeded guide, and the confirmed report's procedure refs
        q("INSERT INTO app.guide_chunk (org_id, guide_id, version, seq, text, char_start, char_end) "
          "VALUES (%s, %s, 1, 0, 'Stay 35 feet back.', 0, 18) RETURNING 1", guide)
        q("INSERT INTO app.report_protocol (org_id, report_id, query_sha256, model) VALUES (%s, %s, %s, 'seed') "
          "RETURNING 1", report, bytes(32))
        # Photo captions (0047): the seeded photo's
        photo = su.execute("SELECT id FROM app.photo WHERE org_id = %s LIMIT 1", (org,)).fetchone()[0]
        q("INSERT INTO app.photo_caption (org_id, photo_id, text, damage, model, search) VALUES "
          "(%s, %s, 'A pole.', '{none_visible}', 'seed', to_tsvector('english', 'A pole.')) RETURNING 1", photo)
        # The digest's AI wording (0054)
        q("INSERT INTO app.digest_draft (org_id, user_id, hours, signature, state, as_of, lines) VALUES "
          "(%s, %s, 12, repeat('0', 64), 'waiting', now(), '[]') RETURNING 1", user)
        q("INSERT INTO app.attestation_override (org_id, install_id, reason, granted_by) VALUES "
          "(%s, 'rls-seed', 'seed', 'seed') RETURNING 1")
        q("INSERT INTO app.dpop_jti (org_id, jkt, jti, expires_at) VALUES (%s, 'rls-seed', 'seed', "
          "now() + interval '1 hour') RETURNING 1")
        q("INSERT INTO app.job_step (org_id, subject, step) VALUES (%s, 'rls-seed', 'seed') RETURNING 1")
        q("INSERT INTO app.session_draft (org_id, session_id, object_key, sha256, bytes, engine, model_id, n_words, "
          "audio_ms) VALUES (%s, %s, 'drafts/seed', sha256('seed'), 4, 'test', 'test', 2, 1000) "
          "ON CONFLICT DO NOTHING RETURNING 1", sid)


@pytest.fixture
def app_conn(pg):
    with psycopg.connect(pg["app"]) as conn:
        yield conn


def test_every_tenant_table_has_forced_rls(superuser):
    tables = superuser.execute(TENANT_TABLES_SQL).fetchall()
    assert {t for t, *_ in tables} >= {"app_user", "device", "session", "audio_chunk", "session_events_part",
                                       "context_event", "device_trail", "trail_batch", "report", "report_revision",
                                       "session_result"}
    for name, rls, force in tables:
        assert rls and force, name
        n = superuser.execute("SELECT count(*) FROM pg_policies WHERE schemaname = 'app' AND tablename = %s "
                              "AND policyname = 'tenant_isolation'", (name,)).fetchone()[0]
        assert n == 1, name


def test_every_primary_key_leads_with_org_id(superuser):
    rows = superuser.execute("""
        SELECT c.relname, (SELECT attname FROM pg_attribute WHERE attrelid = c.oid AND attnum = i.indkey[0])
        FROM pg_index i JOIN pg_class c ON c.oid = i.indrelid JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'app' AND i.indisprimary AND c.relname NOT IN ('org', 'alembic_version')""").fetchall()
    assert rows and all(col == "org_id" for _, col in rows), rows


def test_app_role_cannot_bypass(superuser):
    assert superuser.execute("SELECT rolsuper, rolbypassrls FROM pg_roles WHERE rolname = 'fv_app'").fetchone() == \
        (False, False)
    owned = superuser.execute("SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                              "WHERE n.nspname = 'app' AND pg_get_userbyid(c.relowner) = 'fv_app'").fetchone()[0]
    assert owned == 0


def test_cross_tenant_read_is_empty(app_conn, seeded, superuser):
    for table in tenant_tables(superuser):
        with tx(app_conn, org=seeded["A"]):
            rows = app_conn.execute(f"SELECT org_id FROM app.{table}").fetchall()
            assert rows and all(r[0] == seeded["A"] for r in rows), table


def test_no_context_sees_nothing(app_conn, seeded, superuser):
    for table in [*tenant_tables(superuser), "org"]:
        with app_conn.transaction():
            assert app_conn.execute(f"SELECT count(*) FROM app.{table}").fetchone()[0] == 0, table


def test_cannot_write_into_another_org(app_conn, seeded):
    with pytest.raises(psycopg.errors.InsufficientPrivilege):
        with tx(app_conn, org=seeded["A"]):
            app_conn.execute("INSERT INTO app.app_user (org_id, kc_sub, display_name) VALUES (%s, 'x', 'x')",
                             (seeded["B"],))


def test_cannot_update_delete_or_move_another_orgs_rows(app_conn, seeded, superuser):
    for table in tenant_tables(superuser):
        with tx(app_conn, org=seeded["A"]):
            try:
                n = app_conn.execute(f"UPDATE app.{table} SET org_id = org_id WHERE org_id = %s",
                                     (seeded["B"],)).rowcount
            except psycopg.errors.InsufficientPrivilege:
                n = 0  # append-only ledger: no UPDATE grant at all
            assert n == 0, table
    with pytest.raises(psycopg.errors.InsufficientPrivilege):
        with tx(app_conn, org=seeded["A"]):
            app_conn.execute("UPDATE app.session SET org_id = %s WHERE org_id = %s", (seeded["B"], seeded["A"]))


def test_context_does_not_leak_across_transactions(app_conn, seeded):
    with tx(app_conn, org=seeded["A"]):
        pass
    with app_conn.transaction():
        assert app_conn.execute("SELECT app.current_org()").fetchone()[0] is None


def test_api_refuses_to_start_as_a_privileged_role(pg):
    app = create_app(make_settings(pg).model_copy(update={"database_url": pg["super"]}),
                     keys=StaticKeySource(jwks()))
    with pytest.raises(RuntimeError, match="fv_app"):
        with TestClient(app):
            pass
