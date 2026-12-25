"""`app.digest_draft`: the AI wording of the storm digest (digestdraft.py), each person's latest.

`lines` is the digest as that person saw it when they asked: what the model is given, and nothing else.
`signature` identifies what it said, so the same digest is not worded twice. RLS: tenant; the queries read the
caller's own row, or one with the signature of the digest the caller sees.

Revision ID: 0054
Revises: 0053
"""

from alembic import op

revision = "0054"
down_revision = "0053"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.digest_draft (
  org_id          uuid NOT NULL,
  user_id         uuid NOT NULL,
  storm_event_id  text,
  territory_id    text,
  hours           int NOT NULL CHECK (hours BETWEEN 1 AND 72),
  signature       text NOT NULL CHECK (signature ~ '^[0-9a-f]{64}$'),
  state           text NOT NULL CHECK (state IN ('waiting', 'ready', 'failed')),
  reason          text CHECK (reason IN ('busy', 'model', 'checks')),
  as_of           timestamptz NOT NULL,
  requested_at    timestamptz NOT NULL DEFAULT now(),
  lines           jsonb NOT NULL,
  sentences       jsonb NOT NULL DEFAULT '[]',
  model           text CHECK (char_length(model) BETWEEN 1 AND 120),
  PRIMARY KEY (org_id, user_id),
  FOREIGN KEY (org_id, user_id) REFERENCES app.app_user (org_id, id),
  CHECK ((state = 'failed') = (reason IS NOT NULL)),
  CHECK ((state = 'ready') = (model IS NOT NULL))
);
CREATE INDEX digest_draft_signature ON app.digest_draft (org_id, signature) WHERE state = 'ready';

ALTER TABLE app.digest_draft ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.digest_draft FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.digest_draft AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.digest_draft AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
GRANT SELECT, INSERT, UPDATE, DELETE ON app.digest_draft TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
