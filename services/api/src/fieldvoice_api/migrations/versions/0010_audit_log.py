"""Tamper-evident audit log (feature list 26, research 12 open question 4).

`app.audit_event`: one row per security-relevant event, numbered per org, each carrying the hash of the
one before it (`audit.py` computes `hash = sha256(prev_hash || JCS(fields))`). The api can add rows and
read them, nothing more: no UPDATE or DELETE grant, and a trigger refuses both (and TRUNCATE) for every
role, the owner included, so a changed or removed row has to be done by a superuser and then shows up as a
break in the chain (`fieldvoice-admin audit-verify`). The chain head is anchored outside the database
with `fieldvoice-admin audit-anchor`.

Revision ID: 0010
Revises: 0009
"""

from alembic import op

revision = "0010"
down_revision = "0009"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.audit_event (
  org_id     uuid NOT NULL REFERENCES app.org (id),
  seq        bigint NOT NULL CHECK (seq >= 1),
  at         timestamptz NOT NULL,
  actor      text NOT NULL,
  action     text NOT NULL,
  subject    text NOT NULL,
  detail     jsonb NOT NULL DEFAULT '{}'::jsonb,
  request_id text,
  prev_hash  bytea NOT NULL CHECK (length(prev_hash) = 32),
  hash       bytea NOT NULL CHECK (length(hash) = 32),
  PRIMARY KEY (org_id, seq)
);
ALTER TABLE app.audit_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.audit_event FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.audit_event AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
-- fieldvoice-admin records its own changes and verifies chains as fv_owner, across orgs.
CREATE POLICY admin_cli ON app.audit_event AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
GRANT SELECT, INSERT ON app.audit_event TO fv_app;

CREATE FUNCTION app.audit_event_is_append_only() RETURNS trigger LANGUAGE plpgsql AS
$$ BEGIN RAISE EXCEPTION 'app.audit_event is append-only' USING ERRCODE = 'insufficient_privilege'; END $$;
CREATE TRIGGER append_only BEFORE UPDATE OR DELETE ON app.audit_event
  FOR EACH ROW EXECUTE FUNCTION app.audit_event_is_append_only();
CREATE TRIGGER append_only_truncate BEFORE TRUNCATE ON app.audit_event
  FOR EACH STATEMENT EXECUTE FUNCTION app.audit_event_is_append_only();
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
