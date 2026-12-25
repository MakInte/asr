"""DPoP replay cache (plan 13 T5.2): proof `jti`s seen inside their `iat` window, per org and key.

In Postgres rather than in each API process, so a proof replayed to another worker or replica is still
caught (RFC 9449 §11.1). Rows expire with the window and are pruned by the api now and then.

Revision ID: 0004
Revises: 0003
"""

from alembic import op

revision = "0004"
down_revision = "0003"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.dpop_jti (
  org_id     uuid NOT NULL REFERENCES app.org,
  jkt        text NOT NULL,
  jti        text NOT NULL,
  expires_at timestamptz NOT NULL,
  PRIMARY KEY (org_id, jkt, jti)
);
CREATE INDEX dpop_jti_expires ON app.dpop_jti (expires_at);

ALTER TABLE app.dpop_jti ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.dpop_jti FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.dpop_jti AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org()))
  WITH CHECK (org_id = (SELECT app.current_org()));
GRANT SELECT, INSERT, DELETE ON app.dpop_jti TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
