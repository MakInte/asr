"""Signed manifest and signed receipt (plan 13 T5.4, 10 §6.4, 12 R4).

`app.receipt_key` holds each org's receipt-signing keys by version: the kid (RFC 7638 thumbprint), the
public JWK, and from version 2 on the endorsement, a JWS by the previous version over this one. The
private halves are derived from FV_RECEIPT_KEY_SECRET (signing.py) and never stored. The API makes
version 1 on first use; `fieldvoice-admin rotate-receipt-key` adds the next. Rows are never updated or
deleted: a phone may hold a receipt signed by any of them.

`app.session.manifest_jws` keeps the device's signature over the manifest it finalized with.

Revision ID: 0006
Revises: 0005
"""

from alembic import op

revision = "0006"
down_revision = "0005"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.receipt_key (
  org_id      uuid NOT NULL REFERENCES app.org,
  version     integer NOT NULL CHECK (version >= 1),
  kid         text NOT NULL,
  jwk         jsonb NOT NULL,
  endorsement text,
  created_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, version),
  UNIQUE (kid),
  CHECK ((version = 1) = (endorsement IS NULL))
);

ALTER TABLE app.receipt_key ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.receipt_key FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.receipt_key AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org()))
  WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.receipt_key AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
-- The API only makes version 1; rotation is the admin CLI's.
CREATE POLICY api_makes_first ON app.receipt_key AS RESTRICTIVE FOR INSERT TO fv_app WITH CHECK (version = 1);
GRANT SELECT, INSERT ON app.receipt_key TO fv_app;

ALTER TABLE app.session ADD COLUMN manifest_jws text;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
