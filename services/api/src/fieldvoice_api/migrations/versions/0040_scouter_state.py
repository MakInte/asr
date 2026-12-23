"""Where each scouter stands (Rscribe plan T7.11): `app.scouter_state` and `app.scouter_state_event`.

`scouter_state` is one current row per user: what their phone last said (`PUT /devices/{id}/state`, every
change and every minute during a shift) or what the server moved them to itself (a transcript waiting for
their check, their crew's work order). `stale` is not stored: a scouter on shift whose phone has not been
heard (`heartbeat_at`) for 5 minutes reads as stale (scouterstate.STALE_SQL).

`position` is the org's choice (D1, setting `live_positions`): on, the phone's latest coarse fix
(`position_source = 'live'`); off, the location of the scouter's latest report (`'last_report'`), and the
phone's fix is never stored. `reported_at` is the `at` of the last phone report, which makes the PUT
idempotent; `rate_window`/`rate_count` limit it per scouter; `event_at` throttles the dashboard event.

`scouter_state_event` is the append-only history: one row per change of state, not per heartbeat. It holds
positions, so retention treats it as trail (retention.py, data type `trail`): the same rule deletes it, and
a legal hold on the user keeps it.

The state is text with a CHECK, not an enum: a later migration in the same run could not use a new enum
value (env.py runs one transaction), and the previous release's api ignores the tables.

Revision ID: 0040
Revises: 0039
"""

from alembic import op

revision = "0040"
down_revision = "0039"
branch_labels = None
depends_on = None

STATES = "'off_shift', 'available', 'reporting', 'verifying', 'en_route', 'on_job', 'unavailable'"

SQL = rf"""
CREATE TABLE app.scouter_state (
  org_id           uuid NOT NULL,
  user_id          uuid NOT NULL,
  state            text NOT NULL CHECK (state IN ({STATES})),
  since            timestamptz NOT NULL,
  reason           text CHECK (length(reason) <= 200),
  source           text NOT NULL CHECK (source IN ('device', 'server')),
  device_id        uuid,
  shift_id         text CHECK (length(shift_id) <= 64),
  session_id       text,
  work_order_id    text,
  battery          smallint CHECK (battery BETWEEN 0 AND 100),
  position         geography(Point, 4326),
  position_source  text NOT NULL DEFAULT 'none' CHECK (position_source IN ('live', 'last_report', 'none')),
  last_fix_at      timestamptz,
  heartbeat_at     timestamptz,
  reported_at      timestamptz,
  rate_window      timestamptz,
  rate_count       integer NOT NULL DEFAULT 0,
  event_at         timestamptz,
  updated_at       timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, user_id),
  FOREIGN KEY (org_id, user_id) REFERENCES app.app_user (org_id, id),
  CHECK ((position IS NULL) = (position_source = 'none'))
);

CREATE TABLE app.scouter_state_event (
  org_id           uuid NOT NULL,
  id               bigint GENERATED ALWAYS AS IDENTITY,
  user_id          uuid NOT NULL,
  at               timestamptz NOT NULL,
  state            text NOT NULL CHECK (state IN ({STATES})),
  prev_state       text CHECK (prev_state IN ({STATES})),
  reason           text CHECK (length(reason) <= 200),
  source           text NOT NULL CHECK (source IN ('device', 'server')),
  device_id        uuid,
  session_id       text,
  work_order_id    text,
  position         geography(Point, 4326),
  position_source  text NOT NULL DEFAULT 'none' CHECK (position_source IN ('live', 'last_report', 'none')),
  created_at       timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, user_id) REFERENCES app.app_user (org_id, id)
);
CREATE INDEX scouter_state_event_user ON app.scouter_state_event (org_id, user_id, at);
CREATE INDEX scouter_state_event_at ON app.scouter_state_event (org_id, at);

ALTER TABLE app.scouter_state ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.scouter_state FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.scouter_state AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.scouter_state AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
-- Field workers see only their own; the roster is for supervisors and dispatchers (T7.13).
CREATE POLICY fw_own_state ON app.scouter_state AS RESTRICTIVE FOR SELECT TO fv_app
  USING (NOT app.has_role('field_worker') OR app.has_role('supervisor') OR app.has_role('dispatcher')
         OR app.has_role('auditor') OR user_id = (SELECT app.current_user_id()));

ALTER TABLE app.scouter_state_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.scouter_state_event FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.scouter_state_event AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.scouter_state_event AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
CREATE POLICY fw_own_state_events ON app.scouter_state_event AS RESTRICTIVE FOR SELECT TO fv_app
  USING (NOT app.has_role('field_worker') OR app.has_role('supervisor') OR app.has_role('dispatcher')
         OR app.has_role('auditor') OR user_id = (SELECT app.current_user_id()));

GRANT SELECT, INSERT, UPDATE ON app.scouter_state TO fv_app;
-- Append-only for the api; retention deletes old rows as it does trail points. Its `FOR UPDATE` lock needs the
-- UPDATE privilege; the policy lets rows be locked (USING) and refuses every changed row (WITH CHECK).
GRANT SELECT, INSERT, UPDATE, DELETE ON app.scouter_state_event TO fv_app;
CREATE POLICY append_only ON app.scouter_state_event AS RESTRICTIVE FOR UPDATE TO fv_app
  USING (true) WITH CHECK (false);
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
