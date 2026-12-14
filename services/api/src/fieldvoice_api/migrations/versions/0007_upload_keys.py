"""Hardened mode, phone side (plan 13 T5.7, 10 §4.3, 12 R3).

`app.upload_key` holds each org's upload keys by version: the kid (RFC 7638 thumbprint) and the public JWK
of a P-256 HPKE key. Phones in hardened mode seal each Session's data key to the newest one. The private
halves are never in the database or the API process: `fieldvoice-admin create-upload-key` writes them to a
file for the unwrap service (T5.8; a KMS in production). The API only reads this table and signs each key
with the org's receipt key, so a phone accepts it only from its own org. Rows are never updated or deleted.

Revision ID: 0007
Revises: 0006
"""

from alembic import op

revision = "0007"
down_revision = "0006"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.upload_key (
  org_id      uuid NOT NULL REFERENCES app.org,
  version     integer NOT NULL CHECK (version >= 1),
  kid         text NOT NULL,
  jwk         jsonb NOT NULL,
  created_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, version),
  UNIQUE (kid)
);

ALTER TABLE app.upload_key ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.upload_key FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.upload_key AS PERMISSIVE FOR SELECT TO fv_app
  USING (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.upload_key AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
GRANT SELECT ON app.upload_key TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
