"""Faults (plan 14 T6.5, T6.13; 15 §3.5): `app.hazard_flag` and its status history.

A fault is a point with a hazard code, a severity and a status (`reported → assigned → in_progress →
remediated → verified`, plus `cancelled` and `duplicate`). It credits the worker who found it
(`identified_by`) and the one who fixed it (`resolved_by`), who may be in different crews (15 APP-FLT-6),
and whoever verified it. Every crew in the org sees every fault, so RLS is by org only. Each status change
appends a row to `app.hazard_flag_revision` (who, when, where), which the api can't change or delete.

This is the first slice of T6.5: StormEvent, Asset, Crew and WorkOrder wait on 14 Q1 and Q3.

Revision ID: 0015
Revises: 0014
"""

from alembic import op

revision = "0015"
down_revision = "0014"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.hazard_flag (
  org_id         uuid NOT NULL REFERENCES app.org (id),
  id             text NOT NULL DEFAULT 'flt_' || replace(uuidv7()::text, '-', '')
                   CHECK (id ~ '^flt_[0-9a-f]{32}$'),
  version        int NOT NULL DEFAULT 1 CHECK (version >= 1),
  hazard_type    text NOT NULL CHECK (hazard_type ~ '^[a-z][a-z0-9_]{0,47}$'),
  severity       text NOT NULL CHECK (severity IN ('info','low','medium','high','critical')),
  status         text NOT NULL DEFAULT 'reported' CHECK (status IN
                   ('reported','assigned','in_progress','remediated','verified','cancelled','duplicate')),
  geom           geography(Point, 4326) NOT NULL,
  note           text CHECK (length(note) <= 500),
  report_id      text,
  duplicate_of   text,
  identified_by  uuid NOT NULL,
  resolved_by    uuid,
  verified_by    uuid,
  create_key     text,                              -- the creator's Idempotency-Key
  create_sha256  bytea CHECK (length(create_sha256) = 32),
  created_at     timestamptz NOT NULL DEFAULT now(),
  updated_at     timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, identified_by) REFERENCES app.app_user (org_id, id),
  FOREIGN KEY (org_id, resolved_by) REFERENCES app.app_user (org_id, id),
  FOREIGN KEY (org_id, verified_by) REFERENCES app.app_user (org_id, id),
  FOREIGN KEY (org_id, report_id) REFERENCES app.report (org_id, id) ON DELETE SET NULL (report_id),
  FOREIGN KEY (org_id, duplicate_of) REFERENCES app.hazard_flag (org_id, id),
  CHECK ((status = 'duplicate') = (duplicate_of IS NOT NULL))
);
CREATE INDEX hazard_flag_geom ON app.hazard_flag USING gist (geom);
CREATE UNIQUE INDEX hazard_flag_report ON app.hazard_flag (org_id, report_id) WHERE report_id IS NOT NULL;
CREATE UNIQUE INDEX hazard_flag_create_key ON app.hazard_flag (org_id, identified_by, create_key)
  WHERE create_key IS NOT NULL;

CREATE TABLE app.hazard_flag_revision (
  org_id          uuid NOT NULL,
  flag_id         text NOT NULL,
  version         int NOT NULL,                     -- the version this change produced
  from_status     text,                             -- null for the row that filed it
  to_status       text NOT NULL,
  actor           uuid NOT NULL,
  geom            geography(Point, 4326),           -- where the actor was, when the phone sent it
  note            text,
  idempotency_key text,
  request_sha256  bytea NOT NULL CHECK (length(request_sha256) = 32),
  created_at      timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, flag_id, version),
  UNIQUE (org_id, flag_id, idempotency_key),
  FOREIGN KEY (org_id, flag_id) REFERENCES app.hazard_flag (org_id, id) ON DELETE CASCADE
);

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['hazard_flag', 'hazard_flag_revision'] LOOP
    EXECUTE format('ALTER TABLE app.%I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE app.%I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON app.%I AS PERMISSIVE FOR ALL TO fv_app
                      USING (org_id = (SELECT app.current_org()))
                      WITH CHECK (org_id = (SELECT app.current_org()))$p$, t);
  END LOOP;
END $$;
GRANT SELECT, INSERT, UPDATE ON app.hazard_flag TO fv_app;
GRANT SELECT, INSERT ON app.hazard_flag_revision TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
