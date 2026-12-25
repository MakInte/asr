"""The seal sequence: which sealed Sessions each device registration has sent.

`app.device_seal`: one row per sealed Session the server has heard of, finalized or discarded, keyed by
the phone's per-registration counter (`manifest.seal.seq`). A number missing between two rows is a
Session that was sealed and then never reached the server; `flags` holds what looked wrong with its
clock or its hash link when it arrived (sessions.py `seal_flags`). Insert-only for the api.

Revision ID: 0011
Revises: 0010
"""

from alembic import op

revision = "0011"
down_revision = "0010"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.device_seal (
  org_id          uuid NOT NULL,
  device_id       uuid NOT NULL,
  seq             integer NOT NULL CHECK (seq >= 1),
  session_id      text NOT NULL,
  manifest_sha256 bytea NOT NULL CHECK (length(manifest_sha256) = 32),
  prev_sha256     bytea CHECK (prev_sha256 IS NULL OR length(prev_sha256) = 32),
  sealed_utc_ms   bigint NOT NULL,
  created_utc_ms  bigint NOT NULL,
  boot            integer NOT NULL,
  start_mono_ns   bigint NOT NULL,
  disposition     text NOT NULL CHECK (disposition IN ('finalized', 'discarded')),
  flags           jsonb NOT NULL DEFAULT '[]'::jsonb,
  recorded_at     timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, device_id, seq),
  UNIQUE (org_id, session_id),
  FOREIGN KEY (org_id, device_id) REFERENCES app.device (org_id, id)
);
ALTER TABLE app.device_seal ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.device_seal FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.device_seal AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.device_seal AS PERMISSIVE FOR SELECT TO fv_owner USING (true);
GRANT SELECT, INSERT ON app.device_seal TO fv_app;

"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
