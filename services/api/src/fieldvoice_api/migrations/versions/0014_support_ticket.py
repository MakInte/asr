"""Report a problem (plan 14 T6.21).

`app.support_ticket`: what the worker sent from "Report a problem" (their description, app and Android
versions, redacted log lines, upload-queue counts; never audio, a transcript or a location, which the
request schema has no room for), its status, and support's replies. The api inserts and reads; replies and
status changes come from `fieldvoice-admin support-reply` as fv_owner. RLS by org; the api also filters by
author, so a worker only ever lists their own.

Revision ID: 0014
Revises: 0013
"""

from alembic import op

revision = "0014"
down_revision = "0013"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.support_ticket (
  org_id       uuid NOT NULL REFERENCES app.org (id),
  id           uuid NOT NULL DEFAULT gen_random_uuid() UNIQUE,
  user_id      uuid NOT NULL,
  status       text NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'answered', 'closed')),
  description  text NOT NULL CHECK (length(description) BETWEEN 1 AND 4000),
  app_version  text NOT NULL,
  os_version   text NOT NULL,
  logs         jsonb NOT NULL,
  queue        jsonb NOT NULL,
  replies      jsonb NOT NULL DEFAULT '[]'::jsonb,
  created_at   timestamptz NOT NULL DEFAULT now(),
  updated_at   timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id)
);
CREATE INDEX support_ticket_author ON app.support_ticket (org_id, user_id, created_at DESC);
ALTER TABLE app.support_ticket ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.support_ticket FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.support_ticket AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.support_ticket AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
GRANT SELECT, INSERT ON app.support_ticket TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
