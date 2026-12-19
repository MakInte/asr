"""GIS keys: read-only credentials for desktop GIS on the utility's own network (plan 5.2).

ArcGIS Pro and ArcGIS Enterprise can't sign DPoP proofs, so the OGC API Features endpoints also take a
key a user makes for themselves. A key reads what its user can read (their current roles, territories
and status) and nothing else: OGC routes only, GET only. It ends on its own (`expires_at`) and can be
revoked. Only its SHA-256 hash is stored; the key is shown once, when it is made.

Revision ID: 0033
Revises: 0032
"""

from alembic import op

revision = "0033"
down_revision = "0032"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.gis_key (
  org_id        uuid NOT NULL REFERENCES app.org (id),
  id            text NOT NULL DEFAULT app.new_id('gk') CHECK (id ~ '^gk_[0-9a-f]{32}$'),
  user_id       uuid NOT NULL,
  name          text NOT NULL CHECK (length(name) BETWEEN 1 AND 100),
  key_hash      bytea NOT NULL CHECK (length(key_hash) = 32),
  prefix        text NOT NULL CHECK (length(prefix) BETWEEN 4 AND 64),
  created_at    timestamptz NOT NULL DEFAULT now(),
  expires_at    timestamptz NOT NULL,
  revoked_at    timestamptz,
  revoked_by    uuid,
  last_used_at  timestamptz,
  PRIMARY KEY (org_id, id),
  UNIQUE (org_id, key_hash),
  FOREIGN KEY (org_id, user_id) REFERENCES app.app_user (org_id, id),
  FOREIGN KEY (org_id, revoked_by) REFERENCES app.app_user (org_id, id),
  CHECK (expires_at > created_at AND expires_at <= created_at + interval '366 days'),
  CHECK ((revoked_at IS NULL) = (revoked_by IS NULL))
);
CREATE INDEX gis_key_user ON app.gis_key (org_id, user_id, created_at DESC);

ALTER TABLE app.gis_key ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.gis_key FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.gis_key AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.gis_key AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
GRANT SELECT, INSERT, UPDATE ON app.gis_key TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
