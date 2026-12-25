"""Fault links and groups (Rscribe plan T7.21): `app.fault_link`, `app.fault_group`, `hazard_flag.group_id`.

Two reports of one downed wire should be one job, but each keeps its own record. Following Oracle NMS
grouping:

* `fault_link` pairs two faults: `duplicate` (the same hazard) or `related` (worth seeing together, e.g. the
  same feeder). A link is `suggested` by the system (T7.20, T7.22), then `confirmed` or `rejected` by a
  person; one made by hand is confirmed at once. The pair is stored with `a < b` and is unique per kind, so a
  rejected suggestion stays and the same pair is never suggested again. `score` and `reasons` say why the
  system suggested it.
* `fault_group` is what confirmed duplicates make: one `primary_flag_id`, and members that move to the
  existing `duplicate` status with `duplicate_of` = the primary. Every fault in it, the primary too, has
  `hazard_flag.group_id`. `auto`: made by the system; `confirmed`: a person made or confirmed it, and it is
  never regrouped automatically. Splitting takes members out (back to the status they had); a group left
  with no members gets `dissolved_at`. Nothing is deleted.
* `related` links merge nothing: both faults keep their status.

RLS: tenant only. Reads join `hazard_flag`, so a user restricted to territories sees only links between
faults they can see.

Revision ID: 0044
Revises: 0043
"""

from alembic import op

revision = "0044"
down_revision = "0043"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.fault_group (
  org_id           uuid NOT NULL,
  id               text NOT NULL DEFAULT app.new_id('grp') CHECK (id ~ '^grp_[0-9a-f]{32}$'),
  primary_flag_id  text NOT NULL,
  state            text NOT NULL CHECK (state IN ('auto', 'confirmed')),
  created_by       uuid,
  confirmed_by     uuid,
  confirmed_at     timestamptz,
  created_at       timestamptz NOT NULL DEFAULT now(),
  dissolved_at     timestamptz,
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, primary_flag_id) REFERENCES app.hazard_flag (org_id, id),
  FOREIGN KEY (org_id, created_by) REFERENCES app.app_user (org_id, id),
  FOREIGN KEY (org_id, confirmed_by) REFERENCES app.app_user (org_id, id),
  CHECK ((state = 'confirmed') = (confirmed_by IS NOT NULL AND confirmed_at IS NOT NULL))
);
-- One live group per primary.
CREATE UNIQUE INDEX fault_group_primary ON app.fault_group (org_id, primary_flag_id) WHERE dissolved_at IS NULL;

ALTER TABLE app.hazard_flag ADD COLUMN group_id text;
ALTER TABLE app.hazard_flag ADD CONSTRAINT hazard_flag_group_fk
  FOREIGN KEY (org_id, group_id) REFERENCES app.fault_group (org_id, id);
CREATE INDEX hazard_flag_group ON app.hazard_flag (org_id, group_id) WHERE group_id IS NOT NULL;

CREATE TABLE app.fault_link (
  org_id      uuid NOT NULL,
  id          text NOT NULL DEFAULT app.new_id('lnk') CHECK (id ~ '^lnk_[0-9a-f]{32}$'),
  a           text NOT NULL,
  b           text NOT NULL,
  kind        text NOT NULL CHECK (kind IN ('duplicate', 'related')),
  state       text NOT NULL CHECK (state IN ('suggested', 'confirmed', 'rejected')),
  score       real CHECK (score BETWEEN 0 AND 1),
  reasons     jsonb NOT NULL DEFAULT '[]' CHECK (jsonb_typeof(reasons) = 'array'),
  created_by  uuid,
  created_at  timestamptz NOT NULL DEFAULT now(),
  decided_by  uuid,
  decided_at  timestamptz,
  note        text CHECK (char_length(note) <= 500),
  PRIMARY KEY (org_id, id),
  UNIQUE (org_id, a, b, kind),
  CHECK (a < b),
  CHECK ((state = 'suggested') = (decided_at IS NULL)),
  FOREIGN KEY (org_id, a) REFERENCES app.hazard_flag (org_id, id),
  FOREIGN KEY (org_id, b) REFERENCES app.hazard_flag (org_id, id),
  FOREIGN KEY (org_id, created_by) REFERENCES app.app_user (org_id, id),
  FOREIGN KEY (org_id, decided_by) REFERENCES app.app_user (org_id, id)
);
CREATE INDEX fault_link_b ON app.fault_link (org_id, b);

ALTER TABLE app.fault_group ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.fault_group FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.fault_group AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.fault_group AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
GRANT SELECT, INSERT, UPDATE ON app.fault_group TO fv_app;

ALTER TABLE app.fault_link ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.fault_link FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.fault_link AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.fault_link AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
GRANT SELECT, INSERT, UPDATE ON app.fault_link TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
