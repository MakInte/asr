"""Web keys: the DPoP keys of browsers signed in to the console (Rscribe plan T7.35 B1, FUR §9 B1).

In a DPoP-only org every call's key must belong to an enrolled device, and enrolling a device needs
Android key attestation, which a browser can't give. A browser instead makes a non-extractable P-256 key
with WebCrypto and registers its thumbprint here (`POST /web-keys`) right after a fresh sign-in. The key
then counts as the user's for DPoP, but only while the user holds an oversight role (deps.resolve).

Only the thumbprint (RFC 7638) is stored: the key never leaves the browser. A revoked thumbprint stays
revoked, for every user, as with devices.

Revision ID: 0037
Revises: 0036
"""

from alembic import op

revision = "0037"
down_revision = "0036"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.web_key (
  org_id        uuid NOT NULL REFERENCES app.org (id),
  id            text NOT NULL DEFAULT app.new_id('wk') CHECK (id ~ '^wk_[0-9a-f]{32}$'),
  user_id       uuid NOT NULL,
  jkt           text NOT NULL CHECK (jkt ~ '^[A-Za-z0-9_-]{43}$'),
  label         text NOT NULL CHECK (length(label) BETWEEN 1 AND 100),
  user_agent    text CHECK (length(user_agent) <= 300),
  created_at    timestamptz NOT NULL DEFAULT now(),
  revoked_at    timestamptz,
  revoked_by    uuid,
  last_used_at  timestamptz,
  PRIMARY KEY (org_id, id),
  UNIQUE (org_id, jkt),
  FOREIGN KEY (org_id, user_id) REFERENCES app.app_user (org_id, id),
  FOREIGN KEY (org_id, revoked_by) REFERENCES app.app_user (org_id, id),
  CHECK ((revoked_at IS NULL) = (revoked_by IS NULL))
);
CREATE INDEX web_key_user ON app.web_key (org_id, user_id, created_at DESC);

ALTER TABLE app.web_key ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.web_key FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.web_key AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.web_key AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
GRANT SELECT, INSERT, UPDATE ON app.web_key TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
