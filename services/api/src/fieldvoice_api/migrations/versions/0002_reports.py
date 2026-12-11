"""Reports for the stub report endpoint (plan 13 T4.1) and the urgent placeholder (09 §4.7).

A minimal subset of 09 §3.3 `report`/`report_revision`: the review-bundle report object is kept in
`body` (its wire shape), and what the server reasons about (version, type, severity, urgency, review
state) is in columns that win over `body` when rendering. `session_result` holds the bundle-level
parts of a stub result (outcome, transcript, answer), so word fixes have somewhere to go.

Revision ID: 0002
Revises: 0001
"""

from alembic import op

revision = "0002"
down_revision = "0001"
branch_labels = None
depends_on = None

TABLES = r"""
CREATE TABLE app.session_result (
  org_id      uuid NOT NULL,
  session_id  text NOT NULL,
  source      text NOT NULL,                     -- 'stub:<fixture>' until the pipeline exists
  outcome     text CHECK (outcome IN ('report','answer','command','empty')),
  transcript  jsonb,
  answer      jsonb,
  created_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, session_id),
  FOREIGN KEY (org_id, session_id) REFERENCES app.session (org_id, id) ON DELETE CASCADE
);

CREATE TABLE app.report (
  org_id         uuid NOT NULL,
  id             text NOT NULL DEFAULT 'rpt_' || replace(uuidv7()::text, '-', ''),
  session_id     text NOT NULL,
  user_id        uuid NOT NULL,                  -- the author (the session's worker)
  ord            int NOT NULL DEFAULT 0,         -- position in the bundle's `reports`
  version        int NOT NULL DEFAULT 1 CHECK (version >= 1),
  report_type    text NOT NULL,
  severity       text NOT NULL CHECK (severity IN ('info','low','medium','high','critical')),
  urgent         boolean NOT NULL DEFAULT false,
  review_state   text NOT NULL CHECK (review_state IN
                   ('machine_draft','pending_review','confirmed','auto_accepted','withdrawn')),
  review_reason  text,                           -- e.g. location_disputed
  location_review text CHECK (location_review IN ('ok','disputed','user_set')),
  worker_withdrew boolean NOT NULL DEFAULT false,  -- an urgent report the worker cancelled stays visible
  placeholder    boolean NOT NULL DEFAULT false, -- 09 §4.7: created from urgent_hint before ASR
  notify         boolean NOT NULL DEFAULT true,  -- false when the urgent hint was throttled (12 R7)
  body           jsonb NOT NULL,
  created_at     timestamptz NOT NULL DEFAULT now(),
  updated_at     timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, session_id) REFERENCES app.session (org_id, id) ON DELETE CASCADE,
  FOREIGN KEY (org_id, user_id)    REFERENCES app.app_user (org_id, id)
);
CREATE INDEX report_session ON app.report (org_id, session_id, ord);
CREATE INDEX report_urgent_open ON app.report (org_id, created_at DESC) WHERE urgent;

CREATE TABLE app.report_revision (            -- every confirmation and revision, with before/after
  org_id          uuid NOT NULL,
  report_id       text NOT NULL,
  version         int NOT NULL,                -- the version this change produced
  id              text NOT NULL DEFAULT 'rev_' || replace(uuidv7()::text, '-', ''),
  kind            text NOT NULL CHECK (kind IN ('confirmation','revision')),
  actor           uuid NOT NULL,
  idempotency_key text,
  request_sha256  bytea NOT NULL CHECK (length(request_sha256) = 32),
  request         jsonb NOT NULL,
  before          jsonb NOT NULL,
  after           jsonb NOT NULL,
  rerun           text,
  created_at      timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, report_id, version),
  UNIQUE (org_id, report_id, idempotency_key),
  FOREIGN KEY (org_id, report_id) REFERENCES app.report (org_id, id) ON DELETE CASCADE
);
"""

# 09 §3.4's loop, as in 0001: it only touches tenant tables without the policy yet.
RLS_LOOP = r"""
DO $$
DECLARE t regclass;
BEGIN
  FOR t IN
    SELECT c.oid::regclass FROM pg_class c
    JOIN pg_namespace n ON n.oid = c.relnamespace
    JOIN pg_attribute a ON a.attrelid = c.oid AND a.attname = 'org_id' AND NOT a.attisdropped
    WHERE n.nspname = 'app' AND c.relkind IN ('r','p')
      AND NOT EXISTS (SELECT 1 FROM pg_policies p WHERE p.schemaname = 'app'
                      AND p.tablename = c.relname AND p.policyname = 'tenant_isolation')
  LOOP
    EXECUTE format('ALTER TABLE %s ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE %s FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON %s AS PERMISSIVE FOR ALL TO fv_app
                      USING (org_id = (SELECT app.current_org()))
                      WITH CHECK (org_id = (SELECT app.current_org()))$p$, t);
    EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON %s TO fv_app', t);
  END LOOP;
END $$;
"""

POLICIES = r"""
-- Field workers see only their own reports (as fw_own_sessions; 09 §3.4).
CREATE POLICY fw_own_reports ON app.report AS RESTRICTIVE FOR SELECT TO fv_app
  USING (NOT app.has_role('field_worker') OR app.has_role('supervisor') OR app.has_role('auditor')
         OR user_id = (SELECT app.current_user_id()));

-- The revision log is append-only for the api; reports are never deleted by it.
REVOKE UPDATE, DELETE ON app.report_revision FROM fv_app;
REVOKE DELETE ON app.report FROM fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(TABLES)
    op.execute(RLS_LOOP)
    op.execute(POLICIES)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
