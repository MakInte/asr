"""Layered org configuration (plan phase 0.6, config.py): config keys and signed layer files.

`app.config_key` holds the public halves of the org's config-signing keys; the administrator keeps the
private halves off the server. `app.config_layer` keeps every imported layer file, signature included,
append-only; the newest version of each (layer, scope) applies, and a version must be newer than the last,
so an old signed file can't be replayed to undo a later one.

Revision ID: 0019
Revises: 0018
"""

from alembic import op

revision = "0019"
down_revision = "0018"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.config_key (
  org_id      uuid NOT NULL REFERENCES app.org (id),
  kid         text NOT NULL CHECK (length(kid) BETWEEN 16 AND 64),
  jwk         jsonb NOT NULL,
  added_at    timestamptz NOT NULL DEFAULT now(),
  revoked_at  timestamptz,
  PRIMARY KEY (org_id, kid)
);

CREATE TABLE app.config_layer (
  org_id       uuid NOT NULL REFERENCES app.org (id),
  layer        text NOT NULL CHECK (layer IN ('tenant', 'work_function', 'user', 'device')),
  scope        text NOT NULL CHECK ((layer = 'tenant') = (scope = '')),
  version      int NOT NULL CHECK (version >= 1),
  settings     jsonb NOT NULL,
  jws          text NOT NULL,                     -- the signed file as imported
  kid          text NOT NULL,
  imported_at  timestamptz NOT NULL DEFAULT now(),
  imported_by  text NOT NULL,
  PRIMARY KEY (org_id, layer, scope, version),
  FOREIGN KEY (org_id, kid) REFERENCES app.config_key (org_id, kid)
);

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['config_key', 'config_layer'] LOOP
    EXECUTE format('ALTER TABLE app.%I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE app.%I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON app.%I AS PERMISSIVE FOR ALL TO fv_app
                      USING (org_id = (SELECT app.current_org()))
                      WITH CHECK (org_id = (SELECT app.current_org()))$p$, t);
    EXECUTE format($p$CREATE POLICY admin_cli ON app.%I AS PERMISSIVE FOR ALL TO fv_owner
                      USING (true) WITH CHECK (true)$p$, t);
  END LOOP;
END $$;
GRANT SELECT ON app.config_key TO fv_app;
GRANT SELECT, INSERT ON app.config_layer TO fv_app;   -- the setup tool imports through the api (plan 1.6)
CREATE POLICY admin_cli ON app.device AS PERMISSIVE FOR SELECT TO fv_owner USING (true);
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
